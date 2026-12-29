// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.scan.automation

import cats.data.NonEmptyList
import com.daml.ledger.javaapi.data.Transaction
import com.digitalasset.canton.config.ProcessingTimeout
import com.digitalasset.canton.data.CantonTimestamp
import com.digitalasset.canton.lifecycle.{FlagCloseable, HasCloseContext}
import com.digitalasset.canton.logging.{ErrorLoggingContext, NamedLoggerFactory, NamedLogging}
import com.digitalasset.canton.resource.DbStorage
import com.digitalasset.canton.topology.{PartyId, SynchronizerId}
import com.digitalasset.canton.tracing.TraceContext
import com.google.common.annotations.VisibleForTesting
import io.grpc.Status
import org.apache.pekko.NotUsed
import org.apache.pekko.stream.Materializer
import org.apache.pekko.stream.scaladsl.Source
import org.lfdecentralizedtrust.splice.codegen.java.da.types.Tuple2
import org.lfdecentralizedtrust.splice.codegen.java.splice.amulet.{
  ActivityRecorder,
  FeaturedAppKind,
}
import org.lfdecentralizedtrust.splice.environment.BaseLedgerConnection
import org.lfdecentralizedtrust.splice.environment.ledger.api.{
  TransactionTreeUpdate,
  TreeUpdateOrOffsetCheckpoint,
}
import org.lfdecentralizedtrust.splice.scan.store.ScanRewardsReferenceStore
import org.lfdecentralizedtrust.splice.scan.store.db.{
  DbActivityRecordMetaStore,
  DbExtraActivityRecordStore,
}
import org.lfdecentralizedtrust.splice.scan.store.db.DbExtraActivityRecordStore.ExtraActivityRecordT
import org.lfdecentralizedtrust.splice.store.MultiDomainAcsStore
import org.lfdecentralizedtrust.splice.store.MultiDomainAcsStore.IngestionFilter
import org.lfdecentralizedtrust.splice.store.MultiDomainAcsStore.IngestionSink.IngestionStart
import org.lfdecentralizedtrust.splice.store.db.AcsJdbcTypes
import org.lfdecentralizedtrust.splice.util.{
  ExerciseNodeCompanion,
  LegacyOffset,
  SwitchOverTimes,
  Trees,
}
import org.lfdecentralizedtrust.splice.util.FutureUnlessShutdownUtil.futureUnlessShutdownToFuture
import slick.dbio.{DBIO, DBIOAction, Effect, NoStream}
import slick.jdbc.JdbcProfile
import slick.jdbc.canton.ActionBasedSQLInterpolation.Implicits.actionBasedSQLInterpolationCanton

import java.util.concurrent.atomic.AtomicReference
import scala.collection.immutable.VectorMap
import scala.concurrent.{ExecutionContext, Future}
import scala.jdk.CollectionConverters.*

/** Ingestion service for the [[DbExtraActivityRecordStore]]
  *
  * This service ingests the app and asset activity recorded through
  * `ActivityRecorder_DsoRecordActivity` exercises.
  */
class ScanExtraActivityIngestionService(
    extraActivityRecordStore: DbExtraActivityRecordStore,
    activityRecordMetaStore: DbActivityRecordMetaStore,
    domainMigrationId: Long,
    initialRound: Long,
    dsoParty: PartyId,
    synchronizerId: SynchronizerId,
    rewardsReferenceStore: ScanRewardsReferenceStore,
    storage: DbStorage,
    override protected val loggerFactory: NamedLoggerFactory,
)(implicit
    ec: ExecutionContext
) extends NamedLogging
    with AcsJdbcTypes
    with FlagCloseable
    with HasCloseContext {
  import ScanExtraActivityIngestionService.*

  override lazy val profile: JdbcProfile = storage.api.jdbcProfile
  import profile.api.jdbcActionExtensionMethods

  override protected def timeouts = new ProcessingTimeout

  private val storeId: Int = extraActivityRecordStore.storeId

  private val lastIngestedRecordTimeRef =
    new AtomicReference[Option[CantonTimestamp]](None)

  def lastIngestedRecordTime: Option[CantonTimestamp] = lastIngestedRecordTimeRef.get()

  @VisibleForTesting
  private[scan] def advanceLastIngestedRecordTime(ts: CantonTimestamp): Unit = {
    val _ = lastIngestedRecordTimeRef.updateAndGet {
      case curr @ Some(c) if ts < c => curr
      case _ => Some(ts)
    }
  }

  lazy val ingestionSink: MultiDomainAcsStore.IngestionSink =
    new MultiDomainAcsStore.IngestionSink {

      override def ingestionFilter: IngestionFilter = IngestionFilter(
        primaryParty = dsoParty,
        includeTemplates = Seq.empty,
        includeInterfaces = Seq.empty,
        includeCreatedEventBlob = false,
      )

      override def initialize(connection: BaseLedgerConnection)(implicit
          traceContext: TraceContext,
          mat: Materializer,
      ): Future[IngestionStart] = {
        logger.info("Initializing")
        for {
          _ <- rewardsReferenceStore.waitUntilInitialized
          _ <- futureUnlessShutdownToFuture(
            storage.update(
              sql"""
               insert into store_last_ingested_offsets (store_id, migration_id)
               values ($storeId, $domainMigrationId)
               on conflict do nothing
               """.asUpdate,
              "extraActivity.initialize.1",
            )
          )
          lastIngestedOffset <- futureUnlessShutdownToFuture(
            storage.query(readOffsetAction(), "extraActivity.initialize.2")
          )
        } yield lastIngestedOffset match {
          case Some(offset) =>
            logger.info(s"Resumed at offset $offset")
            IngestionStart.ResumeAtOffset(offset)
          case None =>
            logger.info("No ingested data, starting at the latest offset")
            IngestionStart.UpdateHistoryInitAtLatestOffset
        }
      }

      override def ingestAcsStreamInBatches(
          source: Source[Seq[BaseLedgerConnection.ActiveContractsItem], NotUsed],
          offset: Long,
      )(implicit tc: TraceContext, mat: Materializer): Future[Unit] = {
        logger.info(s"Starting at offset $offset, no ACS is ingested.")
        Future.unit
      }

      override def ingestUpdateBatch(batch: NonEmptyList[TreeUpdateOrOffsetCheckpoint])(implicit
          traceContext: TraceContext
      ): Future[Unit] =
        processBatch(batch).flatMap(insertBatch)
    }

  @VisibleForTesting
  private[automation] def processBatch(
      batch: NonEmptyList[TreeUpdateOrOffsetCheckpoint]
  )(implicit tc: TraceContext): Future[ProcessedExtraActivityBatch] = {
    val items = batch.toList
    val parsed = parseExtraActivities(items, synchronizerId)
    val recordTimes = batchRecordTimes(items, synchronizerId)
    val minRecordTimeO = recordTimes.minOption
    val maxRecordTimeO = recordTimes.maxOption
    for {
      roundInfoByTime <- rewardsReferenceStore.lookupActiveOpenMiningRounds(
        (parsed.map(_.recordTime) ++ minRecordTimeO ++ maxRecordTimeO).distinct
      )
      records <- computeActivityRecords(parsed, roundInfoByTime)
      firstActiveRoundO <- minRecordTimeO.flatMap(roundInfoByTime.get) match {
        case Some(round) =>
          // Extra activity is not ingested for rounds that opened before the switch-over, so if
          // ingestion starts before the switch-over time, then we have data from the initialRound.
          lookupExtraActivityEnabled(round.opensAt).map(enabled =>
            Some(if (enabled) round.roundNumber else initialRound - 1)
          )
        case None => Future.successful(None)
      }
      lastArchivedRoundO <- maxRecordTimeO match {
        case Some(maxRecordTime) =>
          roundInfoByTime.get(maxRecordTime) match {
            // In case we have an active round associated with maxRecordTime
            // Then we must have observed the `maxActiveRound - 1` round's
            // archival in ScanRewardsReferenceStore
            case Some(round) => Future.successful(Some(round.roundNumber - 1))
            // During the reference store's bootstrap no round may be associated with
            // maxRecordTime even after the first archival, so fall back to a lookup.
            case None => rewardsReferenceStore.lookupLatestArchivedOpenMiningRound(maxRecordTime)
          }
        case None => Future.successful(None)
      }
    } yield ProcessedExtraActivityBatch(
      lastOffset = batch.last.offset,
      lastIsCheckpoint = batch.last match {
        case _: TreeUpdateOrOffsetCheckpoint.Checkpoint => true
        case _: TreeUpdateOrOffsetCheckpoint.Update => false
      },
      records = records,
      minRecordTimeO = minRecordTimeO,
      firstActiveRoundO = firstActiveRoundO,
      lastArchivedRoundO = lastArchivedRoundO,
      maxRecordTimeO = maxRecordTimeO,
    )
  }

  /** Whether extra activity is enabled according to the `DsoRules` active at the round's `openAt` time.
    * This guard exists to synchronize the extra activity ingestion among SVs.
    *
    * For the guard to work correctly the switch-over time must be equal to or
    * greater than the `record_time` when the `DsoRules` is updated with the switch-over time.
    */
  private def lookupExtraActivityEnabled(roundOpensAt: CantonTimestamp)(implicit
      tc: TraceContext
  ): Future[Boolean] =
    rewardsReferenceStore
      .lookupDsoRulesAsOf(roundOpensAt)
      .map { dsoRulesO =>
        val dsoRules = dsoRulesO.getOrElse(
          // We should never hit this; as we have round info in store and must have DsoRules also
          throw Status.INTERNAL
            .withDescription(
              s"Round info present as of roundOpensAt=$roundOpensAt, but no DsoRules found"
            )
            .asRuntimeException()
        )
        SwitchOverTimes.hasSwitchedOverAsOf(
          roundOpensAt,
          dsoRules,
          SwitchOverTimes.EnableExtraActivityAfter,
        )
      }

  /** Assign each activity the oldest round open at its record time.
    * Filter the activity of parties to only those that are featured as of that round's opensAt.
    */
  private def computeActivityRecords(
      parsed: Seq[ParsedExtraActivity],
      roundInfoByTime: Map[CantonTimestamp, ScanRewardsReferenceStore.ActiveRoundInfo],
  )(implicit tc: TraceContext): Future[Seq[ExtraActivityRecordT]] =
    Future
      .traverse(parsed) { activity =>
        roundInfoByTime.get(activity.recordTime) match {
          case None =>
            logger.debug(
              s"No round data found for recordTime=${activity.recordTime}, skipping extra activity of update ${activity.updateId}"
            )
            Future.successful(None)
          case Some(round) =>
            lookupExtraActivityEnabled(round.opensAt).flatMap {
              case true =>
                rewardsReferenceStore
                  .lookupFeaturedAppPartiesAsOf(round.opensAt)
                  .map(filterByFARight(activity, round.roundNumber, _))
              case false =>
                logger.info(
                  s"Extra activity is not enabled for round ${round.roundNumber}, skipping extra activity of update ${activity.updateId}"
                )
                Future.successful(None)
            }
        }
      }
      .map(_.flatten)

  private def filterByFARight(
      activity: ParsedExtraActivity,
      roundNumber: Long,
      featuredAppParties: ScanRewardsReferenceStore.FeaturedAppParties,
  )(implicit tc: TraceContext): Option[ExtraActivityRecordT] = {
    val providers = featuredAppParties.providers
    val (appActivity, ignoredApps) = activity.appActivity.partition { case (party, _) =>
      providers.contains(party.toProtoPrimitive)
    }
    val (assetActivity, ignoredAssets) = activity.assetActivity.partition { case (party, _) =>
      providers.get(party.toProtoPrimitive).exists(_._1 == FeaturedAppKind.FAK_ASSET)
    }
    if (ignoredApps.nonEmpty)
      logger.info(
        s"Ignoring app activity in round $roundNumber of update ${activity.updateId}, " +
          s"as the parties are not featured: ${ignoredApps.map(_._1).mkString(", ")}"
      )
    if (ignoredAssets.nonEmpty)
      logger.info(
        s"Ignoring asset activity in round $roundNumber of update ${activity.updateId}, " +
          s"as the parties are not featured with kind FAK_Asset: ${ignoredAssets.map(_._1).mkString(", ")}"
      )
    Option.when(appActivity.nonEmpty || assetActivity.nonEmpty)(
      ExtraActivityRecordT(
        roundNumber = roundNumber,
        recordTime = activity.recordTime.toMicros,
        appProviderParties = appActivity.map(_._1.toProtoPrimitive),
        appActivityWeights = appActivity.map(_._2),
        assetActivityProviderParties = assetActivity.map(_._1.toProtoPrimitive),
        assetActivityWeights = assetActivity.map(_._2),
      )
    )
  }

  private def insertBatch(
      processed: ProcessedExtraActivityBatch
  )(implicit tc: TraceContext): Future[Unit] = {
    val action: DBIO[Option[Option[DbActivityRecordMetaStore.MetaCheckResult]]] =
      readOffsetAction().flatMap {
        case Some(lastIngestedOffset) if processed.lastOffset <= lastIngestedOffset =>
          if (processed.lastIsCheckpoint) {
            // We can receive a checkpoint with an offset equal to the last ingested one, which is safe to ignore.
            if (processed.lastOffset < lastIngestedOffset)
              logger.warn(
                s"Checkpoint offset ${processed.lastOffset} < last ingested offset $lastIngestedOffset, skipping database actions. " +
                  "This is expected if the SQL query was automatically retried after a transient database error. " +
                  "Otherwise, this is unexpected and most likely caused by two identical UpdateIngestionService instances " +
                  "ingesting into the same logical database."
              )
          } else
            logger.warn(
              s"Update offset ${processed.lastOffset} <= last ingested offset $lastIngestedOffset, skipping database actions. " +
                "This is expected if the SQL query was automatically retried after a transient database error. " +
                "Otherwise, this is unexpected and most likely caused by two identical UpdateIngestionService instances " +
                "ingesting into the same logical database."
            )
          DBIO.successful(None)
        case _ =>
          for {
            // We ensure that the meta row exist, and its last archived round
            // updated on every batch, even when there are no activity records to insert.
            metaCheckResultO <- processed.minRecordTimeO match {
              case Some(minRecordTime) =>
                extraActivityRecordStore.insertExtraActivityRecordsDBIO(
                  activityRecordMetaStore,
                  processed.records,
                  firstRecordTime = minRecordTime,
                  firstActiveRoundO = processed.firstActiveRoundO,
                  lastArchivedRoundO = processed.lastArchivedRoundO,
                )
              case None => DBIO.successful(None)
            }
            _ <- updateOffsetDBIO(processed.lastOffset)
          } yield Some(metaCheckResultO)
      }
    futureUnlessShutdownToFuture(
      storage.queryAndUpdate(action.transactionally, "extraActivity.insertBatch")
    ).map {
      case Some(metaCheckResultO) =>
        // Post-commit: only mark the meta as checked if the meta check actually ran.
        metaCheckResultO.foreach(activityRecordMetaStore.markExtraMetaCheckedIfPositive)
        processed.maxRecordTimeO.foreach(advanceLastIngestedRecordTime)
        logger.info(
          s"Ingested up to offset ${processed.lastOffset}, inserted ${processed.records.size} extra activity records"
        )
      case None => ()
    }
  }

  private def readOffsetAction(): DBIOAction[Option[Long], NoStream, Effect.Read] =
    sql"""
      select last_ingested_offset
      from store_last_ingested_offsets
      where store_id = $storeId and migration_id = $domainMigrationId
    """
      .as[Option[String]]
      .headOption
      .map(_.flatten.map(LegacyOffset.Api.assertFromStringToLong(_)))

  private def updateOffsetDBIO(offset: Long): DBIOAction[Int, NoStream, Effect.Write] =
    sql"""
      update store_last_ingested_offsets
      set last_ingested_offset = ${lengthLimited(LegacyOffset.Api.fromLong(offset))}
      where store_id = $storeId and migration_id = $domainMigrationId
    """.asUpdate
}

object ScanExtraActivityIngestionService {

  object ActivityRecorderDsoRecordActivity
      extends ExerciseNodeCompanion.Mk(
        template = ActivityRecorder.COMPANION,
        choice = ActivityRecorder.CHOICE_ActivityRecorder_DsoRecordActivity,
      )

  final case class ParsedExtraActivity(
      offset: Long,
      updateId: String,
      recordTime: CantonTimestamp,
      appActivity: Seq[(PartyId, Long)],
      assetActivity: Seq[(PartyId, Long)],
  )

  /** The result of processing a batch
    *
    * @param lastOffset         the offset of the last update or checkpoint in the batch
    * @param lastIsCheckpoint   whether the last element of the batch is an offset checkpoint
    * @param records            the extra activity records of the batch that need to be inserted
    * @param minRecordTimeO     the lowest record time in the batch, from both
    *                           transactions and offset checkpoints
    * @param firstActiveRoundO  the oldest round open as of `minRecordTimeO`.
    *                           This would be `initialRound - 1` if
    *                           `minRecordTimeO` is before the switch-over time.
    * @param lastArchivedRoundO the highest archived round as of the batch's highest record time
    * @param maxRecordTimeO     the highest record time on in the batch, from both
    *                           transactions and offset checkpoints
    */
  final case class ProcessedExtraActivityBatch(
      lastOffset: Long,
      lastIsCheckpoint: Boolean,
      records: Seq[ExtraActivityRecordT],
      minRecordTimeO: Option[CantonTimestamp],
      firstActiveRoundO: Option[Long],
      lastArchivedRoundO: Option[Long],
      maxRecordTimeO: Option[CantonTimestamp],
  )

  /** Extracts the `ActivityRecorder_DsoRecordActivity` exercises from the transactions in the batch
    * that are on the given synchronizer.
    */
  @VisibleForTesting
  private[automation] def parseExtraActivities(
      items: Seq[TreeUpdateOrOffsetCheckpoint],
      synchronizerId: SynchronizerId,
  )(implicit lc: ErrorLoggingContext): Seq[ParsedExtraActivity] =
    items.flatMap {
      case TreeUpdateOrOffsetCheckpoint.Update(TransactionTreeUpdate(tree), updateSynchronizerId)
          if updateSynchronizerId == synchronizerId =>
        parseTransaction(tree)
      case _ => None
    }

  /** The activities of all `ActivityRecorder_DsoRecordActivity` exercises in the transaction,
    * combined into one with the weights summed per party, as the store keeps a single record
    * per record time.
    */
  private def parseTransaction(
      tree: Transaction
  )(implicit lc: ErrorLoggingContext): Option[ParsedExtraActivity] = {
    val exercises = Trees.foldTree(tree, Vector.empty[ActivityRecorderDsoRecordActivity.Arg])(
      onCreate = (acc, _, _) => acc,
      onExercise = (acc, exercised, _) =>
        exercised match {
          case ActivityRecorderDsoRecordActivity(node) => acc :+ node.argument.value
          case _ => acc
        },
    )
    Option.when(exercises.nonEmpty)(
      ParsedExtraActivity(
        offset = tree.getOffset,
        updateId = tree.getUpdateId,
        recordTime = CantonTimestamp.assertFromInstant(tree.getRecordTime),
        appActivity = sumByParty(exercises.map(_.appActivity)),
        assetActivity = sumByParty(exercises.map(_.assetActivity)),
      )
    )
  }

  /** The record times of the given synchronizer in the batch,
    * from both transactions and offset checkpoints.
    */
  private def batchRecordTimes(
      items: Seq[TreeUpdateOrOffsetCheckpoint],
      synchronizerId: SynchronizerId,
  ): Seq[CantonTimestamp] =
    items.flatMap {
      case TreeUpdateOrOffsetCheckpoint.Update(TransactionTreeUpdate(tree), updateSynchronizerId)
          if updateSynchronizerId == synchronizerId =>
        Seq(CantonTimestamp.assertFromInstant(tree.getRecordTime))
      case TreeUpdateOrOffsetCheckpoint.Update(_, _) => Seq.empty
      case TreeUpdateOrOffsetCheckpoint.Checkpoint(checkpoint) =>
        checkpoint.getSynchronizerTimes.asScala.toSeq.collect {
          case syncTime
              if SynchronizerId.tryFromString(syncTime.getSynchronizerId) == synchronizerId =>
            CantonTimestamp.assertFromInstant(syncTime.getRecordTime)
        }
    }

  private def toActivities(
      activities: java.util.List[Tuple2[String, java.lang.Long]]
  ): Seq[(PartyId, Long)] =
    activities.asScala.toSeq.map { t =>
      PartyId.tryFromProtoPrimitive(t._1) -> t._2.longValue()
    }

  /** Sums the weights per party, keeping the order in which the parties first appear. */
  private def sumByParty(
      activities: Seq[java.util.List[Tuple2[String, java.lang.Long]]]
  ): Seq[(PartyId, Long)] =
    activities
      .flatMap(toActivities)
      .foldLeft(VectorMap.empty[PartyId, Long]) { case (acc, (party, weight)) =>
        acc.updated(party, acc.getOrElse(party, 0L) + weight)
      }
      .toSeq
}
