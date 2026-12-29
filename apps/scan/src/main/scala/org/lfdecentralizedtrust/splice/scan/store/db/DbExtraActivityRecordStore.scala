// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.scan.store.db

import com.digitalasset.nonempty.NonEmpty
import org.lfdecentralizedtrust.splice.util.FutureUnlessShutdownUtil.futureUnlessShutdownToFuture
import org.lfdecentralizedtrust.splice.scan.store.db.DbActivityRecordMetaStore.MetaCheckResult
import com.digitalasset.canton.data.CantonTimestamp
import com.digitalasset.canton.lifecycle.CloseContext
import com.digitalasset.canton.logging.{NamedLoggerFactory, NamedLogging}
import com.digitalasset.canton.resource.DbStorage
import com.digitalasset.canton.resource.DbStorage.Implicits.BuilderChain.*
import com.digitalasset.canton.tracing.TraceContext
import com.digitalasset.canton.lifecycle.*
import com.digitalasset.canton.config.ProcessingTimeout
import com.google.common.annotations.VisibleForTesting
import slick.jdbc.{GetResult, PostgresProfile}
import slick.jdbc.canton.ActionBasedSQLInterpolation.Implicits.actionBasedSQLInterpolationCanton
import slick.dbio.DBIO

import scala.concurrent.{ExecutionContext, Future}

object DbExtraActivityRecordStore {

  /** Extra activity record contributed by an
    * `ActivityRecorder_DsoRecordActivity` exercise (CIP-0104).
    * `store_id` is injected from the store descriptor on insert; the DB
    * PK is `(store_id, record_time)`.
    */
  final case class ExtraActivityRecordT(
      roundNumber: Long,
      recordTime: Long,
      appProviderParties: Seq[String],
      appActivityWeights: Seq[Long],
      assetActivityProviderParties: Seq[String] = Seq.empty,
      assetActivityWeights: Seq[Long] = Seq.empty,
  )

  def apply(
      storeDescriptor: org.lfdecentralizedtrust.splice.store.db.StoreDescriptor,
      storage: DbStorage,
      isFirstSv: Boolean,
      initialRound: Long,
      loggerFactory: NamedLoggerFactory,
  )(implicit
      ec: ExecutionContext,
      cc: CloseContext,
      tc: TraceContext,
  ): Future[DbExtraActivityRecordStore] =
    org.lfdecentralizedtrust.splice.store.db.StoreDescriptorStore
      .getStoreIdForDescriptor(storeDescriptor, storage)
      .map(storeId =>
        new DbExtraActivityRecordStore(storage, storeId, isFirstSv, initialRound, loggerFactory)
      )
}

/** Row store for extra-activity records contributed by
  * `ActivityRecorder_DsoRecordActivity` exercises (CIP-0104),
  * backed by `extra_app_activity_record_store`.
  */
class DbExtraActivityRecordStore private (
    storage: DbStorage,
    val storeId: Int,
    isFirstSv: Boolean,
    initialRound: Long,
    override protected val loggerFactory: NamedLoggerFactory,
)(implicit
    ec: ExecutionContext
) extends NamedLogging
    with org.lfdecentralizedtrust.splice.store.db.AcsJdbcTypes
    with org.lfdecentralizedtrust.splice.store.db.AcsQueries
    with FlagCloseable
    with HasCloseContext {

  val profile: slick.jdbc.JdbcProfile = PostgresProfile
  private implicit val dbProfile: DbStorage.Profile = storage.profile

  override protected def timeouts = new ProcessingTimeout

  private[store] object Tables {
    val extraActivityRecords = "extra_app_activity_record_store"
  }

  type ExtraActivityRecordT = DbExtraActivityRecordStore.ExtraActivityRecordT

  private implicit val getResultExtraActivityRecord: GetResult[ExtraActivityRecordT] =
    GetResult { prs =>
      DbExtraActivityRecordStore.ExtraActivityRecordT(
        roundNumber = prs.<<[Long],
        recordTime = prs.<<[Long],
        appProviderParties = stringSeqGetResult(prs),
        appActivityWeights = longSeqGetResult(prs),
        assetActivityProviderParties = stringSeqGetResult(prs),
        assetActivityWeights = longSeqGetResult(prs),
      )
    }

  private def batchInsertExtraActivityRecords(items: Seq[ExtraActivityRecordT]) =
    if (items.isEmpty) {
      DBIO.successful(0)
    } else {
      val values = sqlCommaSeparated(
        items.map { row =>
          sql"""($storeId, ${row.roundNumber}, ${row.recordTime},
                ${row.appProviderParties}, ${row.appActivityWeights},
                ${row.assetActivityProviderParties}, ${row.assetActivityWeights})"""
        }
      )
      (sql"""
        insert into #${Tables.extraActivityRecords}(
          store_id, round_number, record_time,
          app_provider_parties, app_activity_weights,
          asset_activity_provider_parties, asset_activity_weights
        ) values """ ++ values ++ sql" ON CONFLICT DO NOTHING").asUpdate
    }

  /** Insert extra activity records and ensure the extra-side meta row exists.
    *
    * The meta store is passed in rather than held as a field, because
    * `DbActivityRecordMetaStore` itself depends on this store (for `storeId`).
    *
    * On a fresh firstSV with no archived rounds, bootstraps round
    * `initialRound` as complete, same as the app activity meta initialization.
    *
    * Yields `Some(result)` when the meta ensure actually ran, so the
    * caller can flip the post-commit memoization flag via
    * `metaStore.markExtraMetaCheckedIfPositive`. Yields `None` when the
    * ensure was skipped (no earliest round known) so the caller does not
    * mark checked for a batch that didn't attempt the insert.
    */
  def insertExtraActivityRecordsDBIO(
      metaStore: DbActivityRecordMetaStore,
      items: Seq[ExtraActivityRecordT],
      firstRecordTime: CantonTimestamp,
      firstActiveRoundO: Option[Long] = None,
      lastArchivedRoundO: Option[Long] = None,
  )(implicit tc: TraceContext): DBIO[Option[MetaCheckResult]] = {
    val insertRecords =
      if (items.isEmpty) DBIO.successful(())
      else
        batchInsertExtraActivityRecords(items).map { _ =>
          logger.info(s"Inserted ${items.size} extra activity records.")
        }

    // earliestRound: the oldest round open at the earliest record_time of this batch.
    // or (initialRound - 1) on firstSV, so earliestRoundWithCompleteAppActivity()
    // returns initialRound (correct for non-zero-round bootstrap).
    val earliestRound = if (isFirstSv) Some(initialRound - 1) else firstActiveRoundO

    // lastArchived: the highest round archived as of this batch.
    //   - From the caller when available
    //   - Bootstrapped to initialRound on a fresh firstSV so the
    //     complete-activity window covers the first TBAR round
    val lastArchived = lastArchivedRoundO.orElse(if (isFirstSv) Some(initialRound) else None)

    for {
      _ <- insertRecords
      ensureResultO <- earliestRound match {
        case Some(earliest) =>
          metaStore.ensureExtraMetaDBIO((firstRecordTime, earliest), lastArchived).map(Some(_))
        case None => DBIO.successful(None)
      }
      _ <- (ensureResultO, lastArchivedRoundO) match {
        case (Some(DbActivityRecordMetaStore.Resume), Some(round)) =>
          metaStore.updateExtraLastArchivedRoundDBIO(round)
        case _ => DBIO.successful(0)
      }
    } yield ensureResultO
  }

  @VisibleForTesting
  def insertExtraActivityRecordsForTesting(
      items: Seq[ExtraActivityRecordT]
  )(implicit tc: TraceContext): Future[Unit] =
    if (items.isEmpty) Future.unit
    else
      futureUnlessShutdownToFuture(
        storage.update_(
          batchInsertExtraActivityRecords(items),
          "extraActivity.insertExtraActivityRecords.batch",
        )
      )

  /** One row per `record_time` (schema PK is `(store_id, record_time)`).
    *
    * TODO(#249): gate on `extra_app_activity_record_meta.started_ingesting_at`
    * once the extras-ingestion service writes it, mirroring
    * `DbAppActivityRecordStore.getRecordsByVerdictRowIds`.
    */
  def getRecordsByRecordTimes(
      recordTimes: Seq[Long]
  )(implicit tc: TraceContext): Future[Map[Long, ExtraActivityRecordT]] =
    NonEmpty.from(recordTimes) match {
      case None => Future.successful(Map.empty)
      case Some(nel) =>
        futureUnlessShutdownToFuture(
          storage.query(
            (sql"""
              select round_number, record_time,
                     app_provider_parties, app_activity_weights,
                     asset_activity_provider_parties, asset_activity_weights
              from #${Tables.extraActivityRecords}
              where store_id = $storeId and """ ++ DbStorage
              .toInClause("record_time", nel))
              .as[ExtraActivityRecordT],
            "extraActivity.getRecordsByRecordTimes",
          )
        ).map(_.map(r => r.recordTime -> r).toMap)
    }

  /** Read every row for this store's `store_id`, ordered by
    * `(round_number, record_time)`.
    */
  @VisibleForTesting
  def getRecordsForTesting()(implicit tc: TraceContext): Future[Seq[ExtraActivityRecordT]] =
    futureUnlessShutdownToFuture(
      storage.query(
        sql"""
          select round_number, record_time,
                 app_provider_parties, app_activity_weights,
                 asset_activity_provider_parties, asset_activity_weights
          from #${Tables.extraActivityRecords}
          where store_id = $storeId
          order by round_number, record_time
        """.as[ExtraActivityRecordT],
        "extraActivity.getRecordsForTesting",
      )
    )
}
