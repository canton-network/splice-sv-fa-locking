// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.scan.store

import com.digitalasset.canton.logging.NamedLoggerFactory
import com.digitalasset.canton.logging.NamedLogging
import com.digitalasset.canton.tracing.TraceContext
import org.lfdecentralizedtrust.splice.scan.automation.ScanExtraActivityIngestionService
import org.lfdecentralizedtrust.splice.scan.store.db.{
  DbAppActivityRecordStore,
  DbExtraActivityRecordStore,
  DbScanVerdictStore,
}
import org.lfdecentralizedtrust.splice.store.TreeUpdateWithMigrationId
import org.lfdecentralizedtrust.splice.store.UpdateHistory
import com.digitalasset.canton.data.CantonTimestamp
import org.lfdecentralizedtrust.splice.store.{PageLimit, TimestampWithMigrationId}
import scala.collection.immutable.SortedMap

import scala.concurrent.{ExecutionContext, Future}

/** Combines data from UpdateHistory store and DbScanVerdictStore, for events endpoints */
class ScanEventStore(
    val verdictStore: DbScanVerdictStore,
    val updateHistory: UpdateHistory,
    val extraActivityRecordStore: DbExtraActivityRecordStore,
    val extraActivityIngestion: ScanExtraActivityIngestionService,
    protected val loggerFactory: NamedLoggerFactory,
)(implicit ec: ExecutionContext)
    extends NamedLogging {

  type VerdictT = DbScanVerdictStore.VerdictT
  type TransactionViewT = DbScanVerdictStore.TransactionViewT
  type AppAndAssetActivityRecordT = DbAppActivityRecordStore.AppAndAssetActivityRecordT
  type ExtraActivityRecordT = DbExtraActivityRecordStore.ExtraActivityRecordT
  type Verdict = (VerdictT, Seq[TransactionViewT])
  type Event = (Option[Verdict], Option[TreeUpdateWithMigrationId])
  type EventWithExtras =
    (Option[Verdict], Option[TreeUpdateWithMigrationId], Option[ExtraActivityRecordT])

  /** Lean variant; HTTP responses must use [[getEventByUpdateIdWithExtras]] per CIP-104. */
  def getEventByUpdateId(
      updateId: String,
      currentMigrationId: Long,
  )(implicit tc: TraceContext): Future[Option[Event]] = {
    for {
      // the cap must be computed before, to not include events that shouldn't be included in the response
      currentCap <- resolveCurrentMigrationCap(
        verdictStore.lastIngestedRecordTime,
        updateHistory.lastIngestedRecordTime,
        extraActivityIngestion.lastIngestedRecordTime,
        currentMigrationId,
      )
      (verdictO, updateO) <- {
        updateHistory
          .getUpdate(updateId)
          .flatMap(update => verdictStore.getVerdictByUpdateId(updateId).map(_ -> update))
      }
      verdictWithViewsO <- verdictO match {
        case Some(v) => verdictStore.listTransactionViews(v.rowId).map(views => Some((v, views)))
        case None => Future.successful(None)
      }
    } yield {
      val isAllowed = ScanEventStore.allowF(afterO = None, currentMigrationId, currentCap)
      val updateAllowed = updateO.forall(u => isAllowed(u.migrationId, u.update.update.recordTime))
      val verdictAllowed = verdictO.forall(v => isAllowed(v.migrationId, v.recordTime))
      if (!updateAllowed || !verdictAllowed) None
      else if (updateO.isEmpty && verdictWithViewsO.isEmpty) None
      else Some((verdictWithViewsO, updateO))
    }
  }

  /** Like [[getEventByUpdateId]] but also returns the matching [[ExtraActivityRecordT]], if any. */
  def getEventByUpdateIdWithExtras(
      updateId: String,
      currentMigrationId: Long,
  )(implicit tc: TraceContext): Future[Option[EventWithExtras]] = {
    for {
      currentCap <- resolveCurrentMigrationCap(
        verdictStore.lastIngestedRecordTime,
        updateHistory.lastIngestedRecordTime,
        extraActivityIngestion.lastIngestedRecordTime,
        currentMigrationId,
      )
      (verdictO, updateO) <- {
        updateHistory
          .getUpdate(updateId)
          .flatMap(update => verdictStore.getVerdictByUpdateId(updateId).map(_ -> update))
      }
      (verdictWithViewsO, extraO) <- {
        val viewsF = verdictO match {
          case Some(v) => verdictStore.listTransactionViews(v.rowId).map(views => Some((v, views)))
          case None => Future.successful(None)
        }
        val extrasF = eventRecordTime(verdictO, updateO) match {
          case Some(rt) => getExtraActivityRecords(Seq(rt)).map(_.get(rt))
          case None => Future.successful(None)
        }
        viewsF.zip(extrasF)
      }
    } yield {
      val isAllowed = ScanEventStore.allowF(afterO = None, currentMigrationId, currentCap)
      val updateAllowed = updateO.forall(u => isAllowed(u.migrationId, u.update.update.recordTime))
      val verdictAllowed = verdictO.forall(v => isAllowed(v.migrationId, v.recordTime))
      if (!updateAllowed || !verdictAllowed) None
      else if (updateO.isEmpty && verdictWithViewsO.isEmpty) None
      else Some((verdictWithViewsO, updateO, extraO))
    }
  }

  /** Lean variant; HTTP responses must use [[getEventsWithExtras]] per CIP-104. */
  def getEvents(
      afterO: Option[TimestampWithMigrationId],
      currentMigrationId: Long,
      limit: PageLimit,
  )(implicit tc: TraceContext): Future[Seq[Event]] = {
    for {
      // the cap must be computed before, to not include events that shouldn't be included in the response
      currentCap <- resolveCurrentMigrationCap(
        verdictStore.lastIngestedRecordTime,
        updateHistory.lastIngestedRecordTime,
        extraActivityIngestion.lastIngestedRecordTime,
        currentMigrationId,
      )
      (updatesAll, verdictsAll) <- {
        // launch them in parallel
        val verdictsF = verdictStore.listVerdicts(
          afterO = afterO,
          includeImportUpdates = false,
          limit = limit.limit,
        )
        val updatesF = updateHistory.getUpdatesWithoutImportUpdates(afterO, limit)
        verdictsF.flatMap(verdicts => updatesF.map(_ -> verdicts))
      }
      isAllowed = ScanEventStore.allowF(afterO, currentMigrationId, currentCap)
      cappedVerdicts = verdictsAll.filter(v => isAllowed(v.migrationId, v.recordTime))
      // Fetch views only for filtered verdicts
      viewsByVerdictRowId <- verdictStore.listTransactionViewsByVerdictRowIds(
        cappedVerdicts.map(_.rowId)
      )
    } yield mergeVerdictsAndUpdates(
      cappedVerdicts,
      viewsByVerdictRowId,
      updatesAll.filter(u => isAllowed(u.migrationId, u.update.update.recordTime)),
    ).iterator
      .take(limit.limit)
      .map(_._2)
      .toSeq
  }

  /** Like [[getEvents]] but also returns the matching [[ExtraActivityRecordT]] for each event, if any. */
  def getEventsWithExtras(
      afterO: Option[TimestampWithMigrationId],
      currentMigrationId: Long,
      limit: PageLimit,
  )(implicit tc: TraceContext): Future[Seq[EventWithExtras]] = {
    for {
      currentCap <- resolveCurrentMigrationCap(
        verdictStore.lastIngestedRecordTime,
        updateHistory.lastIngestedRecordTime,
        extraActivityIngestion.lastIngestedRecordTime,
        currentMigrationId,
      )
      (updatesAll, verdictsAll) <- {
        val verdictsF = verdictStore.listVerdicts(
          afterO = afterO,
          includeImportUpdates = false,
          limit = limit.limit,
        )
        val updatesF = updateHistory.getUpdatesWithoutImportUpdates(afterO, limit)
        verdictsF.flatMap(verdicts => updatesF.map(_ -> verdicts))
      }
      isAllowed = ScanEventStore.allowF(afterO, currentMigrationId, currentCap)
      cappedVerdicts = verdictsAll.filter(v => isAllowed(v.migrationId, v.recordTime))
      filteredUpdates = updatesAll.filter(u => isAllowed(u.migrationId, u.update.update.recordTime))
      recordTimes = (cappedVerdicts.map(_.recordTime) ++
        filteredUpdates.map(_.update.update.recordTime)).distinct
      (viewsByVerdictRowId, extrasByRecordTime) <- {
        val viewsF = verdictStore.listTransactionViewsByVerdictRowIds(cappedVerdicts.map(_.rowId))
        val extrasF = getExtraActivityRecords(recordTimes)
        viewsF.zip(extrasF)
      }
    } yield mergeVerdictsAndUpdates(
      cappedVerdicts,
      viewsByVerdictRowId,
      filteredUpdates,
    ).iterator
      .take(limit.limit)
      .map { case (k, (vOpt, uOpt)) =>
        (vOpt, uOpt, extrasByRecordTime.get(k.timestamp))
      }
      .toSeq
  }

  def getLatestEventRecordTime(
      currentMigrationId: Long
  )(implicit tc: TraceContext): Future[Option[CantonTimestamp]] =
    resolveCurrentMigrationCap(
      verdictStore.lastIngestedRecordTime,
      updateHistory.lastIngestedRecordTime,
      extraActivityIngestion.lastIngestedRecordTime,
      currentMigrationId,
    ).map(ts => if (ts == CantonTimestamp.MinValue) None else Some(ts))

  def getAppAndAssetActivityRecords(verdictRowIds: Seq[Long])(implicit
      tc: TraceContext
  ): Future[Map[Long, AppAndAssetActivityRecordT]] =
    verdictStore.appActivityRecordStore.getRecordsByVerdictRowIds(verdictRowIds)

  // `CantonTimestamp`-shaped facade over the micros-shaped
  // DbExtraActivityRecordStore.getRecordsByRecordTimes.
  private def getExtraActivityRecords(recordTimes: Seq[CantonTimestamp])(implicit
      tc: TraceContext
  ): Future[Map[CantonTimestamp, ExtraActivityRecordT]] =
    extraActivityRecordStore
      .getRecordsByRecordTimes(recordTimes.map(_.toMicros))
      .map(_.map { case (micros, record) =>
        CantonTimestamp.ofEpochMicro(micros) -> record
      })

  // Verdict and update signals fall back to the DB max; extras has no fallback,
  // so a fresh process surfaces no events until its first ingested batch.
  private def resolveCurrentMigrationCap(
      memVerdictRt: Option[CantonTimestamp],
      memUpdateRt: Option[CantonTimestamp],
      memExtrasRt: Option[CantonTimestamp],
      currentMigrationId: Long,
  )(implicit tc: TraceContext): Future[CantonTimestamp] = {
    val verdictF = memVerdictRt match {
      case some @ Some(_) => Future.successful(some)
      case None => verdictStore.maxVerdictRecordTime(currentMigrationId)
    }
    val updateF = memUpdateRt match {
      case some @ Some(_) => Future.successful(some)
      case None => verdictStore.maxUpdateRecordTime(currentMigrationId)
    }
    for {
      v <- verdictF
      u <- updateF
    } yield {
      val cap = ScanEventStore.getCurrentMigrationCap(v, u, memExtrasRt)
      logger.debug(
        s"resolveCurrentMigrationCap=$cap pinned by ${ScanEventStore.pinningSignal(v, u, memExtrasRt)}"
      )
      cap
    }
  }

  // Verdict's recordTime wins when both are present; falls back to the update.
  private def eventRecordTime(
      verdictO: Option[VerdictT],
      updateO: Option[TreeUpdateWithMigrationId],
  ): Option[CantonTimestamp] =
    verdictO
      .map(_.recordTime)
      .orElse(updateO.map(_.update.update.recordTime))

  private def mergeVerdictsAndUpdates(
      cappedVerdicts: Seq[VerdictT],
      viewsByVerdictRowId: Map[Long, Seq[TransactionViewT]],
      filteredUpdates: Seq[TreeUpdateWithMigrationId],
  ): SortedMap[TimestampWithMigrationId, Event] = {
    val verdictEntries: Iterator[(TimestampWithMigrationId, Verdict)] =
      cappedVerdicts.iterator.map { v =>
        val k = TimestampWithMigrationId(v.recordTime, v.migrationId)
        k -> (v -> viewsByVerdictRowId.getOrElse(v.rowId, Seq.empty))
      }
    val fromUpdates = filteredUpdates.iterator.foldLeft(
      SortedMap.empty[TimestampWithMigrationId, Event]
    ) { case (acc, u) =>
      val k = TimestampWithMigrationId(u.update.update.recordTime, u.migrationId)
      acc.updated(k, (None, Some(u)))
    }
    verdictEntries.foldLeft(fromUpdates) { case (acc, (k, v)) =>
      acc.get(k) match {
        case Some((_, uOpt)) => acc.updated(k, (Some(v), uOpt))
        case None => acc.updated(k, (Some(v), None))
      }
    }
  }
}

// Filtering logic extracted out for unit testing
object ScanEventStore {
  def allowF(
      afterO: Option[TimestampWithMigrationId],
      currentMigrationId: Long,
      currentMigrationCap: CantonTimestamp,
  )(mig: Long, rt: CantonTimestamp): Boolean = {
    afterO match {
      case Some(TimestampWithMigrationId(afterRt, afterMig)) if mig == afterMig =>
        if (mig < currentMigrationId) rt > afterRt
        else rt > afterRt && rt <= currentMigrationCap
      case _ if mig < currentMigrationId =>
        // For prior migrations, stream everything in order
        rt > CantonTimestamp.MinValue
      case _ =>
        rt > CantonTimestamp.MinValue && rt <= currentMigrationCap
    }
  }

  // All three ingestion signals must have caught up; if any is missing,
  // we return MinValue (no events surface) for safety.
  def getCurrentMigrationCap(
      verdictMaxRt: Option[CantonTimestamp],
      updateMaxRt: Option[CantonTimestamp],
      extrasMaxRt: Option[CantonTimestamp],
  ): CantonTimestamp = (verdictMaxRt, updateMaxRt, extrasMaxRt) match {
    case (Some(v), Some(u), Some(e)) =>
      val vu = if (v < u) v else u
      if (vu < e) vu else e
    case _ => CantonTimestamp.MinValue
  }

  // Names the signal (verdict/update/extras) whose timestamp pins the cap.
  def pinningSignal(
      verdictMaxRt: Option[CantonTimestamp],
      updateMaxRt: Option[CantonTimestamp],
      extrasMaxRt: Option[CantonTimestamp],
  ): String = (verdictMaxRt, updateMaxRt, extrasMaxRt) match {
    case (Some(v), Some(u), Some(e)) =>
      if (v <= u && v <= e) "verdict"
      else if (u <= e) "update"
      else "extras"
    case (None, _, _) => "verdict=None"
    case (_, None, _) => "update=None"
    case (_, _, None) => "extras=None"
  }

}
