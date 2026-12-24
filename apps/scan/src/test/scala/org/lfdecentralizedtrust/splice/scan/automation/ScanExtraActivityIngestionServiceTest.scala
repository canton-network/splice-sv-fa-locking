// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.scan.automation

import cats.data.NonEmptyList
import com.daml.ledger.javaapi.data.{
  Event,
  ExercisedEvent,
  OffsetCheckpoint,
  SynchronizerTime,
  Transaction,
  Unit as DamlUnit,
}
import com.digitalasset.canton.data.CantonTimestamp
import com.digitalasset.canton.lifecycle.FutureUnlessShutdown
import com.digitalasset.canton.resource.DbStorage
import com.digitalasset.canton.topology.{PartyId, SynchronizerId}
import com.digitalasset.canton.tracing.TraceContext
import org.lfdecentralizedtrust.splice.codegen.java.da.types.Tuple2
import org.lfdecentralizedtrust.splice.codegen.java.splice.amulet.{
  ActivityRecorder,
  ActivityRecorder_DsoRecordActivity,
  ActivityRecorder_DsoRecordActivityResult,
  FeaturedAppKind,
}
import org.lfdecentralizedtrust.splice.codegen.java.da.time.types.RelTime
import org.lfdecentralizedtrust.splice.codegen.java.splice.cometbft.CometBftConfigLimits
import org.lfdecentralizedtrust.splice.codegen.java.splice.dso.decentralizedsynchronizer.{
  DsoDecentralizedSynchronizerConfig,
  SynchronizerNodeConfigLimits,
}
import org.lfdecentralizedtrust.splice.codegen.java.splice.dsorules.{DsoRules, DsoRulesConfig}
import org.lfdecentralizedtrust.splice.environment.ledger.api.{
  ReassignmentUpdate,
  TransactionTreeUpdate,
  TreeUpdateOrOffsetCheckpoint,
}
import org.lfdecentralizedtrust.splice.scan.rewards.AssetActivityParams
import org.lfdecentralizedtrust.splice.scan.store.{
  ScanExtraActivityRecordStore,
  ScanRewardsReferenceStore,
}
import org.lfdecentralizedtrust.splice.scan.store.db.{
  DbActivityRecordMetaStore,
  DbExtraActivityRecordStore,
}
import org.lfdecentralizedtrust.splice.scan.store.db.DbExtraActivityRecordStore.ExtraActivityRecordT
import org.lfdecentralizedtrust.splice.store.{StoreTestBase, UpdateHistory}
import org.lfdecentralizedtrust.splice.store.MultiDomainAcsStore.IngestionSink.IngestionStart
import org.lfdecentralizedtrust.splice.store.db.SplicePostgresTest
import org.lfdecentralizedtrust.splice.util.SwitchOverTimes

import java.util.{Collections, Optional}
import scala.concurrent.Future
import scala.jdk.CollectionConverters.*
import scala.jdk.OptionConverters.*

class ScanExtraActivityIngestionServiceTest extends StoreTestBase with SplicePostgresTest {
  import ScanExtraActivityIngestionService.*

  "ScanExtraActivityIngestionService" when {

    "parseExtraActivities" should {

      "parse a transaction with only app activity" in {
        val tx = activityTx(time(150), appActivity = Seq(providerParty(3) -> 300L))
        parseExtraActivities(Seq(update(tx)), sync1) shouldBe Seq(
          ParsedExtraActivity(
            offset = tx.getOffset,
            updateId = tx.getUpdateId,
            recordTime = time(150),
            appActivity = Seq(providerParty(3) -> 300L),
            assetActivity = Seq.empty,
          )
        )
      }

      "parse a transaction with only asset activity" in {
        val tx = activityTx(time(150), assetActivity = Seq(providerParty(3) -> 300L))
        parseExtraActivities(Seq(update(tx)), sync1) shouldBe Seq(
          ParsedExtraActivity(
            offset = tx.getOffset,
            updateId = tx.getUpdateId,
            recordTime = time(150),
            appActivity = Seq.empty,
            assetActivity = Seq(providerParty(3) -> 300L),
          )
        )
      }

      "parse a transaction with both activities" in {
        val tx = activityTx(
          time(150),
          appActivity = Seq(providerParty(1) -> 100L, providerParty(2) -> 200L),
          assetActivity = Seq(providerParty(3) -> 300L),
        )
        parseExtraActivities(Seq(update(tx)), sync1) shouldBe Seq(
          ParsedExtraActivity(
            offset = tx.getOffset,
            updateId = tx.getUpdateId,
            recordTime = time(150),
            appActivity = Seq(providerParty(1) -> 100L, providerParty(2) -> 200L),
            assetActivity = Seq(providerParty(3) -> 300L),
          )
        )
      }

      "combine the activities of all exercises in one transaction, summing the weights per party" in {
        val exercise1 = recordActivityEvents(
          appActivity = Seq(providerParty(1) -> 10L),
          assetActivity = Seq(providerParty(2) -> 20L, providerParty(3) -> 30L),
        )
        val exercise2 = recordActivityEvents(
          appActivity = Seq(providerParty(2) -> 60L, providerParty(1) -> 5L),
          assetActivity = Seq(providerParty(3) -> 1L, providerParty(4) -> 13L),
        )
        val tx = mkTx(
          nextOffset(),
          exercise1 ++ exercise2,
          sync1,
          effectiveAt = time(150).toInstant,
          recordTime = time(150).toInstant,
        )
        parseExtraActivities(Seq(update(tx)), sync1) shouldBe Seq(
          ParsedExtraActivity(
            offset = tx.getOffset,
            updateId = tx.getUpdateId,
            recordTime = time(150),
            appActivity = Seq(providerParty(1) -> 15L, providerParty(2) -> 60L),
            assetActivity =
              Seq(providerParty(2) -> 20L, providerParty(3) -> 31L, providerParty(4) -> 13L),
          )
        )
      }

      "ignore other exercises, reassignments, checkpoints and other synchronizers" in {
        val unrelatedTx = mkExerciseTx(nextOffset(), otherExercise(), Seq(otherExercise()), sync1)
        val otherSyncTx = activityTx(time(150), appActivity = Seq(providerParty(1) -> 100L))
        val reassignment = TreeUpdateOrOffsetCheckpoint.Update(
          ReassignmentUpdate(
            mkReassignment(
              nextOffset(),
              toUnassignEvent(
                new ActivityRecorder.ContractId(validContractId(3)),
                "unassign-id",
                sync1,
                sync2,
                1L,
              ),
            )
          ),
          sync1,
        )
        parseExtraActivities(
          Seq(
            update(unrelatedTx),
            update(otherSyncTx, synchronizerId = sync2),
            reassignment,
            checkpoint(sync1 -> time(160)),
          ),
          sync1,
        ) shouldBe empty
      }
    }

    "processBatch" should {

      "keep only the activity of parties featured as of the round's opensAt" in {
        val service = mkService()
        // Round 5: provider 4 is not featured, provider 2 is featured but not as an asset.
        val txRound5 = activityTx(
          time(150),
          appActivity = Seq(providerParty(1) -> 10L, providerParty(4) -> 40L),
          assetActivity = Seq(providerParty(3) -> 30L, providerParty(2) -> 20L),
        )
        // Round 6: provider 1 is no longer featured, so nothing is left.
        val txRound6 = activityTx(time(250), appActivity = Seq(providerParty(1) -> 10L))
        for {
          processed <- service.processBatch(NonEmptyList.of(update(txRound5), update(txRound6)))
        } yield processed.records shouldBe Seq(
          ExtraActivityRecordT(
            roundNumber = 5L,
            recordTime = time(150).toMicros,
            appProviderParties = Seq(providerParty(1).toProtoPrimitive),
            appActivityWeights = Seq(10L),
            assetActivityProviderParties = Seq(providerParty(3).toProtoPrimitive),
            assetActivityWeights = Seq(30L),
          )
        )
      }

      "keep the activity of a transaction with only asset activity" in {
        val service = mkService()
        val tx = activityTx(time(150), assetActivity = Seq(providerParty(3) -> 30L))
        for {
          processed <- service.processBatch(NonEmptyList.of(update(tx)))
        } yield processed.records shouldBe Seq(
          ExtraActivityRecordT(
            roundNumber = 5L,
            recordTime = time(150).toMicros,
            appProviderParties = Seq.empty,
            appActivityWeights = Seq.empty,
            assetActivityProviderParties = Seq(providerParty(3).toProtoPrimitive),
            assetActivityWeights = Seq(30L),
          )
        )
      }

      "keep the app activity but not the asset activity of a party featured as an asset mover" in {
        val service = mkService()
        val tx = activityTx(
          time(150),
          appActivity = Seq(providerParty(5) -> 50L),
          assetActivity = Seq(providerParty(5) -> 55L),
        )
        for {
          processed <- service.processBatch(NonEmptyList.of(update(tx)))
        } yield processed.records shouldBe Seq(
          ExtraActivityRecordT(
            roundNumber = 5L,
            recordTime = time(150).toMicros,
            appProviderParties = Seq(providerParty(5).toProtoPrimitive),
            appActivityWeights = Seq(50L),
            assetActivityProviderParties = Seq.empty,
            assetActivityWeights = Seq.empty,
          )
        )
      }

      "process a checkpoint-only batch without activities" in {
        val service = mkService()
        val onlyCheckpoint = checkpoint(sync1 -> time(300))
        for {
          processed <- service.processBatch(NonEmptyList.of(onlyCheckpoint))
        } yield processed shouldBe ProcessedExtraActivityBatch(
          lastOffset = onlyCheckpoint.offset,
          lastIsCheckpoint = true,
          records = Seq.empty,
          minRecordTimeO = Some(time(300)),
          firstActiveRoundO = Some(6L),
          lastArchivedRoundO = Some(5L),
          maxRecordTimeO = Some(time(300)),
        )
      }

      "drop all extra activity and set firstActiveRoundO as 'initialRound - 1', without the switch-over time" in {
        val service =
          mkService(dsoRulesAsOf = _ => Some(dsoRulesEnablingExtraActivityAfter(None)))
        val batch = NonEmptyList.of(
          update(activityTx(time(150), appActivity = Seq(providerParty(1) -> 10L))),
          update(activityTx(time(250), appActivity = Seq(providerParty(2) -> 20L))),
        )
        for {
          processed <- service.processBatch(batch)
        } yield {
          processed.records shouldBe empty
          processed.minRecordTimeO shouldBe Some(time(150))
          processed.firstActiveRoundO shouldBe Some(initialRound - 1)
        }
      }

      "keep only the activity of rounds opening at or after the switch-over time" in {
        // The switch-over is within round 5, so all of round 5's activity is dropped.
        val enabledAfter = time(180)
        val service = mkService(dsoRulesAsOf = { asOf =>
          if (asOf == round5OpensAt || asOf == round6OpensAt)
            Some(dsoRulesEnablingExtraActivityAfter(Some(enabledAfter)))
          else fail(s"Unexpected DsoRules lookup as of $asOf")
        })
        val batch = NonEmptyList.of(
          update(activityTx(time(150), appActivity = Seq(providerParty(1) -> 10L))),
          // Round 6 opens at 200, so this is also ignored
          update(activityTx(time(199), appActivity = Seq(providerParty(1) -> 20L))),
          update(activityTx(time(250), appActivity = Seq(providerParty(2) -> 30L))),
        )
        for {
          processed <- service.processBatch(batch)
        } yield {
          processed.records shouldBe Seq(
            ExtraActivityRecordT(
              roundNumber = 6L,
              recordTime = time(250).toMicros,
              appProviderParties = Seq(providerParty(2).toProtoPrimitive),
              appActivityWeights = Seq(30L),
            )
          )
          processed.minRecordTimeO shouldBe Some(time(150))
          processed.firstActiveRoundO shouldBe Some(initialRound - 1)
        }
      }

      "use the switch-over time of each round's own DsoRules" in {
        // The switch-over is only configured in the DsoRules active when round 6 opens.
        val service = mkService(dsoRulesAsOf = { asOf =>
          if (asOf == round5OpensAt) Some(dsoRulesEnablingExtraActivityAfter(None))
          else if (asOf == round6OpensAt)
            Some(dsoRulesEnablingExtraActivityAfter(Some(round6OpensAt)))
          else fail(s"Unexpected DsoRules lookup as of $asOf")
        })
        val batch = NonEmptyList.of(
          update(activityTx(time(101), appActivity = Seq(providerParty(1) -> 10L))),
          update(activityTx(time(201), appActivity = Seq(providerParty(2) -> 20L))),
        )
        for {
          processed <- service.processBatch(batch)
        } yield {
          processed.records shouldBe Seq(
            ExtraActivityRecordT(
              roundNumber = 6L,
              recordTime = time(201).toMicros,
              appProviderParties = Seq(providerParty(2).toProtoPrimitive),
              appActivityWeights = Seq(20L),
            )
          )
          processed.minRecordTimeO shouldBe Some(time(101))
          processed.firstActiveRoundO shouldBe Some(initialRound - 1)
        }
      }
    }

    "initialize" should {

      "start at the latest offset without ingested data, and resume at the last ingested offset after a restart" in {
        val batch = NonEmptyList.of(
          update(activityTx(time(150), appActivity = Seq(providerParty(1) -> 10L))),
          checkpoint(sync1 -> time(160)),
        )
        for {
          (service, _, _) <- mkDbService()
          start <- service.ingestionSink.initialize(mockLedgerConnection())
          _ = start shouldBe IngestionStart.UpdateHistoryInitAtLatestOffset
          _ <- service.ingestionSink.ingestUpdateBatch(batch)
          (restartedService, _, _) <- mkDbService()
          restart <- restartedService.ingestionSink.initialize(mockLedgerConnection())
          _ = restart shouldBe IngestionStart.ResumeAtOffset(batch.last.offset)
        } yield succeed
      }
    }

    "ingestUpdateBatch" should {

      "store the records and the meta row of a batch" in {
        val batch = NonEmptyList.of(
          update(
            activityTx(
              time(150),
              appActivity = Seq(providerParty(1) -> 10L),
              assetActivity = Seq(providerParty(3) -> 30L),
            )
          ),
          update(activityTx(time(250), appActivity = Seq(providerParty(2) -> 20L))),
          checkpoint(sync1 -> time(300)),
        )
        for {
          (service, recordStore, metaStore) <- mkDbService()
          _ <- service.ingestionSink.initialize(mockLedgerConnection())
          _ <- service.ingestionSink.ingestUpdateBatch(batch)
          records <- recordStore.getRecordsForTesting()
          meta <- metaStore.lookupExtraActivityRecordMeta()
        } yield {
          records shouldBe Seq(
            ExtraActivityRecordT(
              roundNumber = 5L,
              recordTime = time(150).toMicros,
              appProviderParties = Seq(providerParty(1).toProtoPrimitive),
              appActivityWeights = Seq(10L),
              assetActivityProviderParties = Seq(providerParty(3).toProtoPrimitive),
              assetActivityWeights = Seq(30L),
            ),
            ExtraActivityRecordT(
              roundNumber = 6L,
              recordTime = time(250).toMicros,
              appProviderParties = Seq(providerParty(2).toProtoPrimitive),
              appActivityWeights = Seq(20L),
            ),
          )
          meta.value shouldBe DbActivityRecordMetaStore.ExtraActivityRecordMetaT(
            storeId = recordStore.storeId,
            startedIngestingAt = time(150),
            earliestIngestedRound = 5L,
            lastArchivedRound = Some(5L),
          )
        }
      }

      "skip updates and checkpoints at or before the last ingested offset" in {
        // Created in the order of their offsets. The skipped ones have activity, a round and a
        // record time that would change the stored data if they were ingested.
        val olderUpdate = update(activityTx(time(250), appActivity = Seq(providerParty(2) -> 20L)))
        val olderCheckpoint = checkpoint(sync1 -> time(300))
        val lastUpdate = update(activityTx(time(150), appActivity = Seq(providerParty(1) -> 10L)))
        val lastCheckpoint = checkpoint(sync1 -> time(160))
        for {
          (service, recordStore, metaStore) <- mkDbService()
          sink = service.ingestionSink
          readState = () =>
            for {
              records <- recordStore.getRecordsForTesting()
              meta <- metaStore.lookupExtraActivityRecordMeta()
              resume <- sink.initialize(mockLedgerConnection())
            } yield IngestedState(records, meta, resume, service.lastIngestedRecordTime)
          _ <- sink.initialize(mockLedgerConnection())

          _ <- sink.ingestUpdateBatch(NonEmptyList.of(lastUpdate))
          afterUpdate <- readState()
          _ = afterUpdate.records.map(_.roundNumber) shouldBe Seq(5L)
          _ = afterUpdate.resume shouldBe IngestionStart.ResumeAtOffset(lastUpdate.offset)
          _ <- loggerFactory.assertLogs(
            sink.ingestUpdateBatch(NonEmptyList.of(olderUpdate)),
            _.warningMessage should startWith(
              s"Update offset ${olderUpdate.offset} <= last ingested offset ${lastUpdate.offset}"
            ),
          )
          _ <- loggerFactory.assertLogs(
            sink.ingestUpdateBatch(NonEmptyList.of(lastUpdate)),
            _.warningMessage should startWith(
              s"Update offset ${lastUpdate.offset} <= last ingested offset ${lastUpdate.offset}"
            ),
          )
          _ <- loggerFactory.assertLogs(
            sink.ingestUpdateBatch(NonEmptyList.of(olderCheckpoint)),
            _.warningMessage should startWith(
              s"Checkpoint offset ${olderCheckpoint.offset} < last ingested offset ${lastUpdate.offset}"
            ),
          )
          afterSkipped <- readState()
          _ = afterSkipped shouldBe afterUpdate

          _ <- sink.ingestUpdateBatch(NonEmptyList.of(lastCheckpoint))
          afterCheckpoint <- readState()
          _ = afterCheckpoint.resume shouldBe IngestionStart.ResumeAtOffset(lastCheckpoint.offset)
          // receiving the last ingested checkpoint again is expected, so it logs no warning
          _ <- loggerFactory.assertLogs(
            sink.ingestUpdateBatch(NonEmptyList.of(lastCheckpoint))
          )
          afterSameCheckpoint <- readState()
          _ = afterSameCheckpoint shouldBe afterCheckpoint
        } yield succeed
      }

      "advance the last ingested record time for an ingested batch" in {
        val batch = NonEmptyList.of(
          update(activityTx(time(150), appActivity = Seq(providerParty(1) -> 10L))),
          update(activityTx(time(250), appActivity = Seq(providerParty(2) -> 20L))),
          // the checkpoint's record time is the batch's highest; the other synchronizer's is ignored
          checkpoint(sync1 -> time(300), sync2 -> time(900)),
        )
        for {
          (service, _, _) <- mkDbService()
          _ <- service.ingestionSink.initialize(mockLedgerConnection())
          _ = service.lastIngestedRecordTime shouldBe None
          _ <- service.ingestionSink.ingestUpdateBatch(batch)
          _ = service.lastIngestedRecordTime shouldBe Some(time(300))
        } yield succeed
      }
    }
  }

  private val sync1: SynchronizerId = dummyDomain
  private val sync2: SynchronizerId = dummy2Domain

  private val assetActivityParams = AssetActivityParams(
    extraFeaturedAssetActivityWeight = BigDecimal("0.2"),
    maxExtraFeaturedAssetActivityWeightPerAsset = BigDecimal("0.1"),
    dsoAppActivityWeight = BigDecimal("0.1"),
  )

  // Round 5 is open in [t(100), t(200)), round 6 from t(200) on.
  private val round5OpensAt = time(100)
  private val round6OpensAt = time(200)

  // Distinct from the rounds open in the batches, to tell the two apart in the ingestion start.
  private val initialRound = 2L

  private def roundInfoAt(recordTime: CantonTimestamp) =
    if (recordTime < round5OpensAt) None
    else if (recordTime < round6OpensAt)
      Some(ScanRewardsReferenceStore.ActiveRoundInfo(5L, round5OpensAt, assetActivityParams))
    else Some(ScanRewardsReferenceStore.ActiveRoundInfo(6L, round6OpensAt, assetActivityParams))

  private def featuredAppParties(providers: (PartyId, FeaturedAppKind)*) =
    ScanRewardsReferenceStore.FeaturedAppParties(
      providers = providers.map { case (party, kind) =>
        party.toProtoPrimitive -> (kind, BigDecimal(1))
      }.toMap,
      opsPartyProviders = Map.empty,
    )

  // Providers 1 and 2 are featured apps, provider 3 a featured asset and provider 5 a featured
  // asset mover in round 5.
  // Only provider 2 is still featured in round 6.
  private val round5FeaturedAppParties = featuredAppParties(
    providerParty(1) -> FeaturedAppKind.FAK_BASIC,
    providerParty(2) -> FeaturedAppKind.FAK_BASIC,
    providerParty(3) -> FeaturedAppKind.FAK_ASSET,
    providerParty(5) -> FeaturedAppKind.FAK_ASSETMOVING,
  )
  private val round6FeaturedAppParties = featuredAppParties(
    providerParty(2) -> FeaturedAppKind.FAK_BASIC
  )

  /** A DsoRules whose only relevant field is the extra-activity switch-over time. */
  private def dsoRulesEnablingExtraActivityAfter(enabledAfter: Option[CantonTimestamp]) = {
    val synchronizerId = "domain::id"
    new DsoRules(
      dsoParty.toProtoPrimitive,
      1,
      Collections.emptyMap(),
      Collections.emptyMap(),
      dsoParty.toProtoPrimitive,
      new DsoRulesConfig(
        1,
        1,
        new RelTime(1),
        new RelTime(1),
        new RelTime(1),
        new RelTime(1),
        new RelTime(1),
        new SynchronizerNodeConfigLimits(new CometBftConfigLimits(1, 1, 1, 1, 1)),
        1,
        new DsoDecentralizedSynchronizerConfig(
          Collections.emptyMap(),
          synchronizerId,
          synchronizerId,
        ),
        Optional.empty(),
        Optional.empty(), // voteCooldownTime
        Optional.empty(), // nextScheduledLogicalSynchronizerUpgrade
        Optional.of(
          enabledAfter.toList
            .map(t => SwitchOverTimes.EnableExtraActivityAfter -> t.toInstant)
            .toMap
            .asJava
        ), // svOperationsSwitchOverTimes
      ),
      Collections.emptyMap(),
      true,
    )
  }

  private val alwaysEnabled: CantonTimestamp => Option[DsoRules] =
    _ => Some(dsoRulesEnablingExtraActivityAfter(Some(CantonTimestamp.MinValue)))

  private def mkService(
      dsoRulesAsOf: CantonTimestamp => Option[DsoRules] = alwaysEnabled,
      storage: DbStorage = mock[DbStorage],
      extraActivityRecordStore: DbExtraActivityRecordStore = mock[DbExtraActivityRecordStore],
      activityRecordMetaStore: DbActivityRecordMetaStore = mock[DbActivityRecordMetaStore],
  ): ScanExtraActivityIngestionService = {
    val store = mock[ScanRewardsReferenceStore]
    when(store.waitUntilInitialized).thenReturn(Future.unit)
    when(store.lookupDsoRulesAsOf(any[CantonTimestamp])(any[TraceContext]))
      .thenAnswer((asOf: CantonTimestamp) => Future.successful(dsoRulesAsOf(asOf)))
    when(store.lookupActiveOpenMiningRounds(any[Seq[CantonTimestamp]])(any[TraceContext]))
      .thenAnswer { (times: Seq[CantonTimestamp]) =>
        Future.successful(times.flatMap(t => roundInfoAt(t).map(t -> _)).toMap)
      }
    when(store.lookupFeaturedAppPartiesAsOf(any[CantonTimestamp])(any[TraceContext]))
      .thenAnswer { (asOf: CantonTimestamp) =>
        Future.successful(
          if (asOf == round5OpensAt) round5FeaturedAppParties
          else if (asOf == round6OpensAt) round6FeaturedAppParties
          else fail(s"Unexpected featured app parties lookup as of $asOf")
        )
      }
    new ScanExtraActivityIngestionService(
      extraActivityRecordStore = extraActivityRecordStore,
      activityRecordMetaStore = activityRecordMetaStore,
      domainMigrationId = domainMigrationId,
      initialRound = initialRound,
      dsoParty = dsoParty,
      synchronizerId = sync1,
      rewardsReferenceStore = store,
      storage = storage,
      loggerFactory = loggerFactory,
    )
  }

  /** A service backed by the test database. Calling this again within a test simulates a restart,
    * as the new service uses the same store id.
    */
  private def mkDbService(): Future[
    (ScanExtraActivityIngestionService, DbExtraActivityRecordStore, DbActivityRecordMetaStore)
  ] = {
    // The test storage runs every write twice to check that it is idempotent.
    // insertBatch detects the second run as already ingested, so use the underlying storage.
    val dbStorage = storage.underlying
    for {
      recordStore <- ScanExtraActivityRecordStore(
        dsoParty,
        mkParticipantId("extra-activity-ingestion-test"),
        dbStorage,
        isFirstSv = false,
        initialRound = initialRound,
        loggerFactory,
      )
    } yield {
      val metaStore = new DbActivityRecordMetaStore(
        dbStorage,
        mock[UpdateHistory], // only used for the app activity's meta row
        recordStore,
        DbActivityRecordMetaStore.IngestionVersions(1, 0),
        isFirstSv = false,
        loggerFactory,
      )
      val service = mkService(
        storage = dbStorage,
        extraActivityRecordStore = recordStore,
        activityRecordMetaStore = metaStore,
      )
      (service, recordStore, metaStore)
    }
  }

  /** Everything that ingesting a batch may change. */
  private case class IngestedState(
      records: Seq[ExtraActivityRecordT],
      meta: Option[DbActivityRecordMetaStore.ExtraActivityRecordMetaT],
      resume: IngestionStart,
      lastIngestedRecordTime: Option[CantonTimestamp],
  )

  override protected def cleanDb(
      storage: DbStorage
  )(implicit traceContext: TraceContext): FutureUnlessShutdown[?] =
    resetAllAppTables(storage)

  // The DSO records activity create-and-exercise style: the fresh ActivityRecorder is created
  // and consumed by ActivityRecorder_DsoRecordActivity in the same transaction.
  private def recordActivityEvents(
      appActivity: Seq[(PartyId, Long)],
      assetActivity: Seq[(PartyId, Long)],
  ): Seq[Event] = {
    def toTuples(activities: Seq[(PartyId, Long)]) =
      activities.map { case (party, bytes) =>
        new Tuple2[String, java.lang.Long](party.toProtoPrimitive, bytes)
      }.asJava
    val recorder = contract(
      ActivityRecorder.TEMPLATE_ID_WITH_PACKAGE_ID,
      new ActivityRecorder.ContractId(nextCid()),
      new ActivityRecorder(dsoParty.toProtoPrimitive),
    )
    val exercise = new ExercisedEvent(
      Seq(dsoParty.toProtoPrimitive).asJava,
      0,
      1,
      ActivityRecorder.TEMPLATE_ID_WITH_PACKAGE_ID,
      ActivityRecorder.PACKAGE_NAME,
      None.toJava,
      recorder.contractId.contractId,
      ActivityRecorder.CHOICE_ActivityRecorder_DsoRecordActivity.name,
      new ActivityRecorder_DsoRecordActivity(
        toTuples(appActivity),
        toTuples(assetActivity),
      ).toValue,
      Seq(dsoParty.toProtoPrimitive).asJava,
      true,
      1,
      ActivityRecorder_DsoRecordActivityResult.ACTIVITYRECORDER_DSORECORDACTIVITYRESULT.toValue,
      Seq.empty.asJava,
      true,
    )
    Seq(toCreatedEvent(recorder, signatories = Seq(dsoParty)), exercise)
  }

  private def otherExercise(): ExercisedEvent =
    exercisedEvent(
      validContractId(2),
      DsoRules.TEMPLATE_ID_WITH_PACKAGE_ID,
      None,
      "DsoRules_SomeOtherChoice",
      consuming = false,
      DamlUnit.getInstance(),
      DamlUnit.getInstance(),
    )

  private def update(
      tx: Transaction,
      synchronizerId: SynchronizerId = sync1,
  ): TreeUpdateOrOffsetCheckpoint =
    TreeUpdateOrOffsetCheckpoint.Update(TransactionTreeUpdate(tx), synchronizerId)

  private def checkpoint(times: (SynchronizerId, CantonTimestamp)*): TreeUpdateOrOffsetCheckpoint =
    TreeUpdateOrOffsetCheckpoint.Checkpoint(
      new OffsetCheckpoint(
        nextOffset(),
        times.map { case (sync, t) =>
          new SynchronizerTime(sync.toProtoPrimitive, t.toInstant)
        }.asJava,
      )
    )

  private def activityTx(
      recordTime: CantonTimestamp,
      appActivity: Seq[(PartyId, Long)] = Seq.empty,
      assetActivity: Seq[(PartyId, Long)] = Seq.empty,
  ): Transaction =
    mkTx(
      nextOffset(),
      recordActivityEvents(appActivity, assetActivity),
      sync1,
      effectiveAt = recordTime.toInstant,
      recordTime = recordTime.toInstant,
    )
}
