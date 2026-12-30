// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.integration.tests

import cats.data.NonEmptyList
import cats.syntax.foldable.*
import com.daml.ledger.javaapi.data.codegen.ContractId
import com.digitalasset.canton.discard.Implicits.DiscardOps
import com.digitalasset.canton.topology.PartyId
import com.daml.ledger.javaapi.data.codegen.{Created, Update}
import org.lfdecentralizedtrust.splice.codegen.java.splice
import org.lfdecentralizedtrust.splice.codegen.java.splice.api.token.transferinstructionv1 as tiv1
import org.lfdecentralizedtrust.splice.codegen.java.splice.governancelock as gl
import org.lfdecentralizedtrust.splice.config.ConfigTransforms
import org.lfdecentralizedtrust.splice.console.LedgerApiExtensions.RichPartyId
import org.lfdecentralizedtrust.splice.console.{
  ParticipantClientReference,
  WalletAppClientReference,
}
import org.lfdecentralizedtrust.splice.integration.EnvironmentDefinition
import org.lfdecentralizedtrust.splice.integration.tests.SpliceTests.{
  IntegrationTest,
  SpliceTestConsoleEnvironment,
}
import org.lfdecentralizedtrust.splice.store.PageLimit
import org.lfdecentralizedtrust.splice.util.{GovernanceLockUtil, Tags, WalletTestUtil}
import org.lfdecentralizedtrust.splice.wallet.automation.CollectRewardsAndMergeAmuletsTrigger
import org.lfdecentralizedtrust.splice.wallet.store.{BalanceChangeTxLogEntry, TransferTxLogEntry}

import java.time.Duration
import java.util.Optional
import scala.jdk.CollectionConverters.*
import scala.jdk.OptionConverters.*
import scala.util.control.NonFatal

@org.lfdecentralizedtrust.splice.util.scalatesttags.SpliceAmulet_0_1_25
class GovernanceLockIntegrationTest
    extends IntegrationTest
    with WalletTestUtil
    with WalletTxLogTestUtil
    with GovernanceLockTest {

  override def environmentDefinition: SpliceEnvironmentDefinition =
    EnvironmentDefinition
      .simpleTopology1Sv(this.getClass.getSimpleName)
      // Disable automerging to avoid a race with custom controllers proposals
      // and so the SV coupon top-up case finds unminted coupons.
      //
      // TODO(canton-network/splice-sv-fa-locking#314): use `skip-minting`
      //  for the coupon top-up case instead of relying on this pause.
      .addConfigTransforms((_, config) =>
        ConfigTransforms.updateAutomationConfig(ConfigTransforms.ConfigurableApp.Validator)(
          _.withPausedTrigger[CollectRewardsAndMergeAmuletsTrigger]
        )(config)
      )

  // The issuing round that the SV reward coupon top-up case creates. It is
  // not party-specific, so all later test cases see it. That is why it is
  // archived after the case, even if the case fails.
  private var issuingRoundToArchive: Option[splice.round.IssuingMiningRound.ContractId] = None

  override def testFinished(
      testName: String,
      env: SpliceTestConsoleEnvironment,
  ): Unit =
    try issuingRoundToArchive.foreach(archiveIssuingRound(_)(env))
    catch {
      // Logged, as throwing it would replace the test case's own failure
      case NonFatal(e) =>
        logger.error(s"Failed to archive the issuing round of '$testName'", e)
    } finally {
      issuingRoundToArchive = None
      super.testFinished(testName, env)
    }

  private def archiveIssuingRound(
      issuingRound: splice.round.IssuingMiningRound.ContractId
  )(implicit env: SpliceTestConsoleEnvironment): Unit =
    actAndCheck(
      "the DSO party archives the issuing round",
      sv1Backend.participantClientWithAdminToken.ledger_api_extensions.commands
        .submitJava(
          Seq(dsoParty),
          issuingRound.exerciseArchive().commands.asScala.toSeq,
        ),
    )(
      "Scan no longer has the issuing round",
      _ =>
        sv1ScanBackend.appState.store.multiDomainAcsStore
          .lookupContractById(splice.round.IssuingMiningRound.COMPANION)(
            issuingRound
          )
          .futureValue shouldBe empty,
    ).discard

  private val lockKind = GovernanceLockUtil.LockKind.SuperValidator
  private val lockSubject = "sv1"

  private val targetLockAmount = BigDecimal(20000)
  private val partialSubstitutionAmount = BigDecimal(10000)
  private val remainingLockAmount = targetLockAmount - partialSubstitutionAmount

  private def aliceParticipant(implicit env: SpliceTestConsoleEnvironment) =
    aliceValidatorBackend.participantClientWithAdminToken

  private def bobParticipant(implicit env: SpliceTestConsoleEnvironment) =
    bobValidatorBackend.participantClientWithAdminToken

  private def governanceLocksFor(participant: ParticipantClientReference, owner: PartyId) =
    participant.ledger_api_extensions.acs
      .filterJava(gl.GovernanceLock.COMPANION)(
        owner,
        predicate = c => c.data.owner == owner.toProtoPrimitive && !isVestingLock(c.data),
      )

  private def vestingLocksFor(participant: ParticipantClientReference, owner: PartyId) =
    participant.ledger_api_extensions.acs
      .filterJava(gl.GovernanceLock.COMPANION)(
        owner,
        predicate = c => c.data.owner == owner.toProtoPrimitive && isVestingLock(c.data),
      )

  private def latestEventId(wallet: WalletAppClientReference): Option[String] =
    wallet.listTransactions(None, pageSize = 1).headOption.map(_.eventId)

  /** Checks that the only new wallet history entry is a transfer with the given sender and receiver amounts. */
  private def checkTransferHistory(
      wallet: WalletAppClientReference,
      previousEventId: Option[String],
      sender: (PartyId, BigDecimal),
      receivers: Seq[(PartyId, BigDecimal)],
      svRewardsUsed: BigDecimal = 0,
  ): Unit =
    checkTxHistory(
      wallet,
      Seq({ case entry: TransferTxLogEntry =>
        entry.sender.value.party shouldBe sender._1.toProtoPrimitive
        entry.sender.value.amount shouldBe sender._2
        entry.receivers.map(r => (r.party, r.amount)) shouldBe
          receivers.map { case (party, amount) => (party.toProtoPrimitive, amount) }
        entry.svRewardsUsed.getOrElse(BigDecimal(0)) shouldBe svRewardsUsed
      }),
      previousEventId = previousEventId,
      trafficTopups = IgnoreTopupsDevNet,
    )

  /** Checks that the only new wallet history entry is a balance change of `amount`. */
  private def checkBalanceChangeHistory(
      wallet: WalletAppClientReference,
      previousEventId: Option[String],
      amount: BigDecimal,
  ): Unit =
    checkTxHistory(
      wallet,
      Seq({ case entry: BalanceChangeTxLogEntry =>
        entry.amount shouldBe amount
      }),
      previousEventId = previousEventId,
      trafficTopups = IgnoreTopupsDevNet,
    )

  private def testTokenStandardCompat[CId <: ContractId[?], View](
      ops: TokenStandardOps[CId, View]
  ) = {
    def setup0(
        alice: RichPartyId,
        newLockOwnerFunds: Option[(WalletAppClientReference, BigDecimal)],
        controllers: LockControllers,
    )(implicit env: SpliceTestConsoleEnvironment) = {
      aliceWalletClient.tap(targetLockAmount)
      newLockOwnerFunds.foreach { case (walletClient, amount) =>
        walletClient.tap(amount)
      }

      val targetLockCid = ops.createGovernanceLock(
        aliceParticipant,
        alice,
        lockKind,
        lockSubject,
        amount = targetLockAmount,
        controllers,
      )
      val targetLock = governanceLocksFor(aliceParticipant, alice.partyId).loneElement
      eventually() {
        aliceWalletClient.balance().lockedQty shouldBe targetLockAmount
        newLockOwnerFunds.foreach { case (walletClient, amount) =>
          walletClient.balance().unlockedQty should be >= amount
        }
        // Scan ingests asynchronously and discloses the target lock's `LockedAmulet` on later
        // token standard calls, so wait for it to avoid scan responses changing mid-test.
        sv1ScanBackend.appState.store.multiDomainAcsStore
          .lookupContractById(gl.GovernanceLock.COMPANION)(targetLock.id)
          .futureValue should not be empty
      }

      (targetLockCid, targetLock)
    }

    // alice locks `targetLockAmount`, and bob has `bobFunds` of unlocked funds
    def setup(bobFunds: BigDecimal)(implicit env: SpliceTestConsoleEnvironment) = {
      val aliceParty = onboardWalletUser(aliceWalletClient, aliceValidatorBackend)
      val bobParty = onboardWalletUser(bobWalletClient, bobValidatorBackend)
      val alice = RichPartyId.local(aliceParty)
      val bob = RichPartyId.local(bobParty)

      val (_, targetLock) = setup0(alice, Some((bobWalletClient, bobFunds)), LockControllers())

      (alice, bob, targetLock.data)
    }

    def checkSubstitutionView(
        participant: ParticipantClientReference,
        proposer: PartyId,
        substitutionCid: CId,
        targetOwner: PartyId,
        amount: BigDecimal,
    ) = {
      val (_, view) = ops
        .listTransfers(participant, proposer)
        .filter(_._1.contractId == substitutionCid.contractId)
        .loneElement
      ops.transferValues.sender(view) shouldBe proposer.toProtoPrimitive
      ops.transferValues.receiver(view) shouldBe targetOwner.toProtoPrimitive
      ops.transferValues.amount(view) shouldBe amount
    }

    s"A GovernanceLock substitution created via TSv${ops.version} can be accepted by the owner of the target lock" in {
      implicit env =>
        val (alice, bob, targetLock) = setup(bobFunds = partialSubstitutionAmount)
        val bobBeforeCreate = latestEventId(bobWalletClient)

        val (substitutionCid, _) = ops
          .substituteGovernanceLock(targetLock)(
            bobParticipant,
            bob,
            lockKind,
            lockSubject,
            partialSubstitutionAmount,
            LockControllers(),
            LockControllers(),
          )
          .value

        clue("the substitution is a pending TransferInstruction from bob to alice") {
          checkSubstitutionView(
            bobParticipant,
            bob.partyId,
            substitutionCid,
            alice.partyId,
            partialSubstitutionAmount,
          )
        }

        clue("bob's wallet history shows the funds he locked for the substitution") {
          checkTransferHistory(
            bobWalletClient,
            bobBeforeCreate,
            sender = (bob.partyId, -partialSubstitutionAmount),
            receivers = Seq.empty,
          )
        }

        clue("Scan serves accept and withdraw choice contexts for the substitution") {
          ops
            .getAcceptContext(substitutionCid)
            .disclosedContracts should not be empty
          ops
            .getWithdrawContext(substitutionCid)
            .disclosedContracts should not be empty
        }

        val aliceUnlockedBefore = aliceWalletClient.balance().unlockedQty
        val aliceBeforeAccept = latestEventId(aliceWalletClient)
        val bobBeforeAccept = latestEventId(bobWalletClient)

        actAndCheck(
          "alice accepts the substitution",
          ops.acceptTransfer(aliceParticipant, alice, substitutionCid),
        )(
          "bob owns the substituted lock and alice keeps the remainder",
          _ => {
            // The substitution is gone; bob's only instruction is his new lock
            ops
              .listTransfers(bobParticipant, bob.partyId)
              .map(t => ops.transferValues.receiver(t._2)) shouldBe Seq(
              GovernanceLockUtil.lockManagerParty.toProtoPrimitive
            )

            val bobLock = governanceLocksFor(bobParticipant, bob.partyId).loneElement.data
            BigDecimal(bobLock.amount) shouldBe partialSubstitutionAmount
            GovernanceLockUtil.getGovernanceLockKind(bobLock) shouldBe
              GovernanceLockUtil.getGovernanceLockKind(targetLock)

            val aliceLock = governanceLocksFor(aliceParticipant, alice.partyId).loneElement.data
            BigDecimal(aliceLock.amount) shouldBe remainingLockAmount

            aliceWalletClient
              .balance()
              .unlockedQty shouldBe aliceUnlockedBefore + partialSubstitutionAmount
          },
        )

        clue("the wallet histories show the substituted funds returned to alice") {
          val expectedSender = (bob.partyId, BigDecimal(0))
          val expectedReceivers = Seq((alice.partyId, partialSubstitutionAmount))
          checkTransferHistory(
            aliceWalletClient,
            aliceBeforeAccept,
            expectedSender,
            expectedReceivers,
          )
          checkTransferHistory(bobWalletClient, bobBeforeAccept, expectedSender, expectedReceivers)
        }
    }

    s"A GovernanceLock substitution created via TSv${ops.version} can be withdrawn by the proposer" in {
      implicit env =>
        val (alice, bob, targetLock) = setup(bobFunds = partialSubstitutionAmount)
        val bobUnlockedBefore = bobWalletClient.balance().unlockedQty

        val (substitutionCid, _) = ops
          .substituteGovernanceLock(targetLock)(
            bobParticipant,
            bob,
            lockKind,
            lockSubject,
            partialSubstitutionAmount,
            LockControllers(),
            LockControllers(),
          )
          .value

        clue("bob's funds are locked in the substitution") {
          eventually()(bobWalletClient.balance().lockedQty shouldBe partialSubstitutionAmount)
        }

        val aliceBeforeWithdraw = latestEventId(aliceWalletClient)
        val bobBeforeWithdraw = latestEventId(bobWalletClient)

        actAndCheck(
          "bob withdraws the substitution",
          ops.withdrawTransfer(bobParticipant, bob, substitutionCid),
        )(
          "the substitution is gone, bob's funds are unlocked and alice's lock is unchanged",
          _ => {
            ops.listTransfers(bobParticipant, bob.partyId) shouldBe empty
            bobWalletClient.balance().unlockedQty shouldBe bobUnlockedBefore
            governanceLocksFor(bobParticipant, bob.partyId) shouldBe empty
            BigDecimal(
              governanceLocksFor(aliceParticipant, alice.partyId).loneElement.data.amount
            ) shouldBe targetLockAmount
          },
        )

        clue("the wallet histories show bob's funds unlocked") {
          checkBalanceChangeHistory(bobWalletClient, bobBeforeWithdraw, partialSubstitutionAmount)
          checkBalanceChangeHistory(aliceWalletClient, aliceBeforeWithdraw, BigDecimal(0))
        }
    }

    s"A GovernanceLock substitution created via TSv${ops.version} can be rejected by the owner of the target lock" in {
      implicit env =>
        val (alice, bob, targetLock) = setup(bobFunds = partialSubstitutionAmount)
        val bobUnlockedBefore = bobWalletClient.balance().unlockedQty

        val (substitutionCid, _) = ops
          .substituteGovernanceLock(targetLock)(
            bobParticipant,
            bob,
            lockKind,
            lockSubject,
            partialSubstitutionAmount,
            LockControllers(),
            LockControllers(),
          )
          .value

        clue("Scan serves a reject choice context for the substitution") {
          ops
            .getRejectContext(substitutionCid)
            .disclosedContracts should not be empty
        }

        eventually()(bobWalletClient.balance().lockedQty shouldBe partialSubstitutionAmount)
        val aliceBeforeReject = latestEventId(aliceWalletClient)
        val bobBeforeReject = latestEventId(bobWalletClient)

        actAndCheck(
          "alice rejects the substitution",
          ops.rejectTransfer(aliceParticipant, alice, substitutionCid),
        )(
          "the substitution is gone, bob's funds are unlocked and alice's lock is unchanged",
          _ => {
            ops.listTransfers(bobParticipant, bob.partyId) shouldBe empty
            bobWalletClient.balance().unlockedQty shouldBe bobUnlockedBefore
            governanceLocksFor(bobParticipant, bob.partyId) shouldBe empty
            BigDecimal(
              governanceLocksFor(aliceParticipant, alice.partyId).loneElement.data.amount
            ) shouldBe targetLockAmount
          },
        )

        clue("the wallet histories show bob's funds unlocked") {
          checkBalanceChangeHistory(bobWalletClient, bobBeforeReject, partialSubstitutionAmount)
          checkBalanceChangeHistory(aliceWalletClient, aliceBeforeReject, BigDecimal(0))
        }
    }

    s"A vesting GovernanceLock substitution created via TSv${ops.version} can be accepted by the owner of the target lock" in {
      implicit env =>
        val (alice, bob, _) = setup(bobFunds = targetLockAmount)

        // The default vesting period of SV locks is about a year, so the lock stays vesting for the
        // rest of the test.
        val (vestingLockCid, _) = ops
          .unlockGovernanceLock(
            aliceParticipant,
            NonEmptyList.one(alice),
            lockKind,
            lockSubject,
            unlockAmount = targetLockAmount,
            vestingStartTime = env.environment.clock.now.plusSeconds(30).toInstant,
            targetLockOwner = None,
            LockControllers(),
          )
          .value
        val vestingLock = vestingLocksFor(aliceParticipant, alice.partyId).loneElement.data

        val (substitutionCid, _) = ops
          .substituteVestingLock(vestingLock)(
            bobParticipant,
            bob,
            lockKind,
            lockSubject,
            BigDecimal(vestingLock.amount),
            LockControllers(),
            LockControllers(),
          )
          .value

        clue("the substitution is a pending TransferInstruction from bob to alice") {
          substitutionCid.contractId should not be vestingLockCid.contractId
          checkSubstitutionView(
            bobParticipant,
            bob.partyId,
            substitutionCid,
            alice.partyId,
            BigDecimal(vestingLock.amount),
          )
        }

        // Wait for the wallets to ingest the unlock and the substitution
        val aliceBeforeAccept = eventually() {
          val latest = aliceWalletClient.listTransactions(None, pageSize = 1).loneElement
          inside(latest) { case entry: TransferTxLogEntry =>
            entry.transferInstructionCid shouldBe vestingLockCid.contractId
          }
          Some(latest.eventId)
        }
        eventually()(bobWalletClient.balance().lockedQty shouldBe BigDecimal(vestingLock.amount))
        val bobBeforeAccept = latestEventId(bobWalletClient)
        val aliceUnlockedBefore = aliceWalletClient.balance().unlockedQty

        actAndCheck(
          "alice accepts the substitution",
          ops.acceptTransfer(aliceParticipant, alice, substitutionCid),
        )(
          "bob owns a GovernanceLock with the same vesting schedule and alice has none",
          _ => {
            // The substitution is gone; bob's only instruction is his new lock
            ops
              .listTransfers(bobParticipant, bob.partyId)
              .map(t => ops.transferValues.receiver(t._2)) shouldBe Seq(
              GovernanceLockUtil.lockManagerParty.toProtoPrimitive
            )

            val bobLock = vestingLocksFor(bobParticipant, bob.partyId).loneElement.data
            BigDecimal(bobLock.amount) shouldBe BigDecimal(vestingLock.amount)
            vestingLockSpecification(bobLock).vestingPeriod shouldBe
              vestingLockSpecification(vestingLock).vestingPeriod
            vestingLockSpecification(bobLock).endTime shouldBe
              vestingLockSpecification(vestingLock).endTime
            GovernanceLockUtil.getGovernanceLockKind(bobLock) shouldBe
              GovernanceLockUtil.getGovernanceLockKind(vestingLock)

            vestingLocksFor(aliceParticipant, alice.partyId) shouldBe empty
            aliceWalletClient
              .balance()
              .unlockedQty shouldBe aliceUnlockedBefore + BigDecimal(vestingLock.amount)
          },
        )

        clue("the wallet histories show the substituted funds returned to alice") {
          val expectedSender = (bob.partyId, BigDecimal(0))
          val expectedReceivers = Seq((alice.partyId, BigDecimal(vestingLock.amount)))
          checkTransferHistory(
            aliceWalletClient,
            aliceBeforeAccept,
            expectedSender,
            expectedReceivers,
          )
          checkTransferHistory(bobWalletClient, bobBeforeAccept, expectedSender, expectedReceivers)
        }
    }

    import customControllers.{CheckUpdatedLocks, Parties, Party, TestProposalArgs}

    def substitutionTransferCheckUpdatedLocks(
        newOwner: Parties => Party
    ): CheckUpdatedLocks[CId, View] = (parties, locks) => {
      val (aliceLocks, newOwnerLocks, otherLocks) = locks.foldMap {
        case t @ (_, _, lock) if lock.data.owner == parties.alice.partyId.toProtoPrimitive =>
          (List(t), Nil, Nil)
        case t @ (_, _, lock) if lock.data.owner == newOwner(parties).partyId.toProtoPrimitive =>
          (Nil, List(t), Nil)
        case t => (Nil, Nil, List(t))
      }
      // alice and the new owner each have one lock, no other locks exist
      val (_, aliceLockView, _) = aliceLocks.loneElement
      val (_, newOwnerLockView, _) = newOwnerLocks.loneElement
      otherLocks shouldBe empty

      ops.transferValues.sender(aliceLockView) shouldBe parties.alice.partyId.toProtoPrimitive
      ops.transferValues.sender(newOwnerLockView) shouldBe
        newOwner(parties).partyId.toProtoPrimitive
      ops.transferValues.amount(aliceLockView) shouldBe remainingLockAmount
      ops.transferValues.amount(newOwnerLockView) shouldBe partialSubstitutionAmount
    }

    def substitutionProposalArgs(
        makeControllers: Parties => List[List[Party]],
        makeAcceptProposers: Parties => NonEmptyList[Party],
        makeAcceptors: Parties => List[Party],
    )(implicit env: SpliceTestConsoleEnvironment): TestProposalArgs[CId, View] =
      TestProposalArgs(
        makeControllers = makeControllers,
        makeLockControllers = controllers => LockControllers(substitutionControllers = controllers),
        setupLock = (parties, controllers) => {
          val cid = setup0(
            parties.alice.richPartyId,
            Some((bobWalletClient, partialSubstitutionAmount)),
            controllers,
          )._2.id
          (parties.alice, cid)
        },
        makeAcceptProposers = makeAcceptProposers,
        makeAcceptors = makeAcceptors,
        makeRejectProposers = parties => NonEmptyList.one(parties.bob),
        makeRejectors = parties => NonEmptyList.of(parties.alice, parties.charlie),
        makeWithdrawProposers = parties => NonEmptyList.of(parties.bob),
        propose = (parties, participant, proposers, controllers) => {
          eventually()(bobWalletClient.balance().unlockedQty should be >= partialSubstitutionAmount)

          ops.substituteGovernanceLock(parties.alice.partyId)(
            participant,
            proposers.toList.loneElement,
            lockKind,
            lockSubject,
            partialSubstitutionAmount,
            controllers,
            controllers,
          )
        },
        expectedAmount = partialSubstitutionAmount,
        expectedReceiver = _.alice.partyId,
        makeUpdatedLockOwners = parties => List(parties.alice, parties.bob),
        checkUpdatedLocks = substitutionTransferCheckUpdatedLocks(_.bob),
      )

    s"TSv${ops.version} multi-step substitution with custom controllers" taggedAs Tags.SpliceAmulet_0_1_27 in {
      implicit env =>
        customControllers.testProposal(ops, gl.substitution.GovernanceLockSubstitution.COMPANION)(
          substitutionProposalArgs(
            makeControllers = parties =>
              List(
                List(parties.alice, parties.bob, parties.charlie),
                List(parties.bob, parties.charlie, parties.sv1),
              ),
            makeAcceptProposers = parties => NonEmptyList.one(parties.bob),
            makeAcceptors = parties => List(parties.alice, parties.charlie),
          )
        )
    }

    s"TSv${ops.version} single-step substitution with custom controllers" taggedAs Tags.SpliceAmulet_0_1_27 in {
      implicit env =>
        customControllers
          .testProposalAcceptance(ops, gl.substitution.GovernanceLockSubstitution.COMPANION)(
            substitutionProposalArgs(
              makeControllers =
                parties => List(List(parties.alice, parties.charlie), List(parties.bob)),
              makeAcceptProposers = parties => NonEmptyList.one(parties.bob),
              makeAcceptors = _ => Nil,
            )
          )
    }

    def transferProposalArgs(
        newOwner: Parties => Party,
        makeControllers: Parties => List[List[Party]],
        acceptHostCharlieOnAlice: Boolean,
        makeAcceptProposers: Parties => NonEmptyList[Party],
        makeAcceptors: Parties => List[Party],
    )(implicit env: SpliceTestConsoleEnvironment): TestProposalArgs[CId, View] =
      TestProposalArgs(
        makeControllers = makeControllers,
        makeLockControllers = controllers => LockControllers(substitutionControllers = controllers),
        setupLock = (parties, controllers) => {
          val cid = setup0(
            parties.alice.richPartyId,
            None, // the new owner doesn't need any funds
            controllers,
          )._2.id
          (parties.alice, cid)
        },
        acceptHostCharlieOnAlice = acceptHostCharlieOnAlice,
        makeAcceptProposers = makeAcceptProposers,
        makeAcceptors = makeAcceptors,
        makeRejectProposers = parties => NonEmptyList.one(parties.alice),
        makeRejectors = parties => NonEmptyList.of(parties.charlie, parties.sv1),
        makeWithdrawProposers = parties => NonEmptyList.one(parties.alice),
        propose = (parties, participant, proposers, controllers) =>
          ops.transferGovernanceLock(
            participant,
            proposers,
            lockKind,
            lockSubject,
            newLockOwner = newOwner(parties).partyId,
            targetLockOwner = Some(parties.alice.partyId),
            partialSubstitutionAmount,
            controllers,
            controllers,
          ),
        expectedAmount = partialSubstitutionAmount,
        expectedReceiver = newOwner(_).partyId,
        makeUpdatedLockOwners = parties => List(parties.alice, newOwner(parties)),
        checkUpdatedLocks = substitutionTransferCheckUpdatedLocks(newOwner),
      )

    s"TSv${ops.version} multi-step transfer with custom controllers" taggedAs Tags.SpliceAmulet_0_1_27 in {
      implicit env =>
        customControllers.testProposal(ops, gl.transfer.GovernanceLockTransfer.COMPANION)(
          transferProposalArgs(
            _.bob,
            // alice and bob are automatically added to each controller set in Daml
            makeControllers = parties => List(List(parties.charlie), List(parties.sv1)),
            acceptHostCharlieOnAlice = false,
            makeAcceptProposers = parties => NonEmptyList.one(parties.alice),
            makeAcceptors = parties => List(parties.bob, parties.charlie),
          )
        )
    }

    ops match {
      case `tsv1Operations` =>
      // Single-step transfers require multiple proposers, which are only supported with TSv2
      case `tsv2Operations` =>
        s"TSv${ops.version} single-step transfer with custom controllers" taggedAs Tags.SpliceAmulet_0_1_27 in {
          implicit env =>
            customControllers
              .testProposalAcceptance(ops, gl.transfer.GovernanceLockTransfer.COMPANION)(
                transferProposalArgs(
                  _.charlie,
                  // alice is automatically added to each controller set in Daml
                  makeControllers = parties => List(List(parties.charlie)),
                  acceptHostCharlieOnAlice = true,
                  makeAcceptProposers = parties => NonEmptyList.of(parties.alice, parties.charlie),
                  makeAcceptors = _ => Nil,
                )
              )
        }
    }
  }

  testTokenStandardCompat(tsv1Operations)
  testTokenStandardCompat(tsv2Operations)

  "rejected and withdrawn transfers leave the lock unchanged, and a vesting lock can be transferred" in {
    implicit env =>
      val aliceParty = onboardWalletUser(aliceWalletClient, aliceValidatorBackend)
      val bobParty = onboardWalletUser(bobWalletClient, bobValidatorBackend)
      val alice = RichPartyId.local(aliceParty)
      val bob = RichPartyId.local(bobParty)
      val tapAmount = BigDecimal(100000)
      val initialLockAmount = BigDecimal(40000)
      val vestingTransferAmount = BigDecimal(10000)

      aliceWalletClient.tap(walletAmuletToUsd(tapAmount))
      val lockCid = tsv1Operations.createGovernanceLock(
        aliceParticipant,
        alice,
        lockKind,
        lockSubject,
        initialLockAmount,
        LockControllers(),
      )

      def proposeFullTransfer() = tsv1Operations
        .transferGovernanceLock(
          aliceParticipant,
          NonEmptyList.one(alice),
          lockKind,
          lockSubject,
          bobParty,
          targetLockOwner = None,
          transferAmount = initialLockAmount,
          LockControllers(),
          LockControllers(),
        )
        .value
        ._1

      def checkClosedAndLockUnchanged(proposalCid: tiv1.TransferInstruction.ContractId) = {
        listTransferInstructions(aliceParticipant, aliceParty).map(_._1) should not contain
          proposalCid
        governanceLocksFor(aliceParticipant, aliceParty).map(_.id.contractId) shouldBe
          Seq(lockCid.contractId)
        governanceLocksFor(bobParticipant, bobParty) shouldBe empty
      }

      val rejectedCid = proposeFullTransfer()
      actAndCheck(
        "bob rejects the transfer",
        rejectTransferInstructionV1(bobParticipant, bob, rejectedCid),
      )(
        "the proposal is archived and alice's lock is unchanged",
        _ => checkClosedAndLockUnchanged(rejectedCid),
      )

      val withdrawnCid = proposeFullTransfer()
      actAndCheck(
        "alice withdraws the transfer",
        withdrawTransferInstructionV1(aliceParticipant, alice, withdrawnCid),
      )(
        "the proposal is archived and alice's lock is unchanged",
        _ => checkClosedAndLockUnchanged(withdrawnCid),
      )

      // The default vesting period of SV locks is about a year, so the lock stays vesting for the
      // rest of the test.
      val (vestingLockCid, _) = tsv1Operations
        .unlockGovernanceLock(
          aliceParticipant,
          NonEmptyList.one(alice),
          lockKind,
          lockSubject,
          unlockAmount = initialLockAmount,
          vestingStartTime = env.environment.clock.now.plusSeconds(30).toInstant,
          targetLockOwner = None,
          LockControllers(),
          isValid = _.originalInstructionCid.toScala.exists(
            _.contractId == lockCid.contractId
          ),
        )
        .value
      val vestingLock = vestingLocksFor(aliceParticipant, aliceParty).loneElement.data

      val (vestingTransferCid, _) = tsv1Operations
        .transferVestingLock(vestingLock)(
          aliceParticipant,
          NonEmptyList.one(alice),
          lockKind,
          lockSubject,
          bobParty,
          targetLockOwner = None,
          transferAmount = vestingTransferAmount,
          LockControllers(),
          LockControllers(),
        )
        .value

      actAndCheck(
        "bob accepts the transfer of part of the vesting lock",
        acceptTransferInstructionV1(bobParticipant, bob, vestingTransferCid),
      )(
        "alice and bob own vesting locks with the same vesting schedule",
        _ => {
          val aliceRemainder = vestingLocksFor(aliceParticipant, aliceParty).loneElement
          aliceRemainder.id.contractId should not be vestingLockCid.contractId
          BigDecimal(aliceRemainder.data.amount) shouldBe initialLockAmount - vestingTransferAmount
          aliceRemainder.data.specification shouldBe vestingLock.specification
          val bobLock = vestingLocksFor(bobParticipant, bobParty).loneElement.data
          BigDecimal(bobLock.amount) shouldBe vestingTransferAmount
          bobLock.specification shouldBe vestingLock.specification
        },
      )
  }

  "an SV lock is topped up with SV reward coupons that Scan selects" taggedAs
    Tags.SpliceAmulet_0_1_27 in { implicit env =>
      val aliceParty =
        onboardWalletUser(aliceWalletClient, aliceValidatorBackend)
      // Round numbers far ahead of the network's rounds, which the round
      // automation does not reach.
      val issuingRoundNumber = 1000000L
      val notIssuingRoundNumber = 2000000L
      val issuancePerSvRewardCoupon = BigDecimal(100)

      val now = env.environment.clock.now.toInstant
      val issuingRound = createAsDso(
        new splice.round.IssuingMiningRound(
          dsoParty.toProtoPrimitive,
          new splice.types.Round(issuingRoundNumber),
          BigDecimal(1).bigDecimal,
          BigDecimal(1).bigDecimal,
          BigDecimal(1).bigDecimal,
          issuancePerSvRewardCoupon.bigDecimal,
          now.minusSeconds(60),
          now.plus(Duration.ofDays(1)),
          Optional.empty(),
          Optional.empty(),
        ).create
      )
      issuingRoundToArchive = Some(issuingRound)
      val couponOfNotIssuingRound =
        svRewardCoupon(aliceParty, notIssuingRoundNumber, weight = 10)

      val alice = RichPartyId.local(aliceParty)
      val topUpLockSubject = "sv-coupon-top-up"
      val topUpLockSpecification =
        new gl.governancelockspecification.GLS_FullLock(
          new gl.FullLockSpecification(
            new gl.governancelockkind.GLK_SuperValidatorRightsOwner(
              topUpLockSubject
            ),
            Optional.empty(),
          )
        )
      val lockAmount = BigDecimal(20000)
      val svRewardCouponPercentage = BigDecimal("0.25")

      def amuletsOfAlice() =
        aliceParticipant.ledger_api_extensions.acs
          .filterJava(splice.amulet.Amulet.COMPANION)(aliceParty)

      aliceWalletClient.tap(walletAmuletToUsd(lockAmount))
      val aliceBeforeLock = latestEventId(aliceWalletClient)
      tsv1Operations.createGovernanceLock(
        aliceParticipant,
        alice,
        lockKind,
        topUpLockSubject,
        lockAmount,
        LockControllers(),
      )
      // Also waits for the entry, so it isn't mistaken for the top-up's below
      clue("alice's wallet history shows the funds of the initial lock") {
        checkTransferHistory(
          aliceWalletClient,
          aliceBeforeLock,
          sender = (aliceParty, -lockAmount),
          receivers = Seq.empty,
        )
      }

      // 1000 and 3000 CC, of which a quarter is locked
      val coupon1 = svRewardCoupon(aliceParty, issuingRoundNumber, weight = 10)
      val coupon2 = svRewardCoupon(aliceParty, issuingRoundNumber, weight = 30)
      val mintedAmount = issuancePerSvRewardCoupon * 40

      // The coupons are not disclosed, so alice's participant must have them
      clue(
        "Scan has ingested the coupons and the issuing round, and alice's " +
          "participant has the coupons"
      ) {
        eventually() {
          aliceParticipant.ledger_api_extensions.acs
            .filterJava(splice.amulet.SvRewardCoupon.COMPANION)(aliceParty)
            .map(_.id) should contain allOf (
            coupon1,
            coupon2,
            couponOfNotIssuingRound
          )
          sv1ScanBackend.appState.store.multiDomainAcsStore
            .lookupContractById(splice.round.IssuingMiningRound.COMPANION)(
              issuingRound
            )
            .futureValue should not be empty
          sv1ScanBackend.appState.store
            .listSvRewardCouponsByBeneficiary(
              aliceParty,
              Seq(issuingRoundNumber, notIssuingRoundNumber),
              PageLimit.tryCreate(10),
            )
            .futureValue
            .map(_.contract.contractId) should contain theSameElementsAs Seq(
            coupon1,
            coupon2,
            couponOfNotIssuingRound,
          )
        }
      }

      val amuletsBefore = amuletsOfAlice().map(_.id).toSet
      val aliceBeforeTopUp = latestEventId(aliceWalletClient)
      actAndCheck(
        "alice tops up the lock with 25% of her coupons, through Scan's " +
          "choice context and a transfer of 0 CC", {
          tsv1Operations.executeTransfer(
            aliceParticipant,
            NonEmptyList.one(alice),
            GovernanceLockUtil.lockManagerParty,
            BigDecimal(0),
            description = Some(
              makeInputLockMemo(CreateLock, lockKind, topUpLockSubject)(
                LockControllers()
              ) + s"&${GovernanceLockUtil.Memo.svRewardCouponPercentageKey}=" +
                svRewardCouponPercentage
            ),
            // The coupons fund the lock, not the sender's holdings
            wait = false,
          )
        },
      )(
        "the lock grew by 25% of the minted amount, the rest is liquid, and " +
          "only the coupons of the issuing round are archived",
        _ => {
          val locks = governanceLocksFor(aliceParticipant, aliceParty)
            .filter(_.data.specification == topUpLockSpecification)
          BigDecimal(locks.loneElement.data.amount) shouldBe
            lockAmount + mintedAmount * svRewardCouponPercentage
          amuletsOfAlice()
            .filterNot(amulet => amuletsBefore.contains(amulet.id))
            .map(amulet => BigDecimal(amulet.data.amount.initialAmount))
            .loneElement shouldBe
            mintedAmount * (1 - svRewardCouponPercentage)
          val activeCoupons = aliceParticipant.ledger_api_extensions.acs
            .filterJava(splice.amulet.SvRewardCoupon.COMPANION)(aliceParty)
            .map(_.id)
          activeCoupons should contain(couponOfNotIssuingRound)
          activeCoupons should contain noneOf (coupon1, coupon2)
        },
      )

      clue(
        "alice's wallet history shows the minted amount that was not locked, " +
          "and the SV rewards used"
      ) {
        checkTransferHistory(
          aliceWalletClient,
          aliceBeforeTopUp,
          sender = (aliceParty, mintedAmount * (1 - svRewardCouponPercentage)),
          receivers = Seq.empty,
          svRewardsUsed = mintedAmount,
        )
      }
    }

  private def createAsDso[TCid](update: Update[Created[TCid]])(implicit
      env: SpliceTestConsoleEnvironment
  ): TCid =
    sv1Backend.participantClientWithAdminToken.ledger_api_extensions.commands
      .submitWithResult(
        userId = sv1Backend.config.ledgerApiUser,
        actAs = Seq(dsoParty),
        readAs = Seq.empty,
        update = update,
      )
      .contractId

  private def svRewardCoupon(
      beneficiary: PartyId,
      roundNumber: Long,
      weight: Long,
  )(implicit env: SpliceTestConsoleEnvironment) =
    createAsDso(
      new splice.amulet.SvRewardCoupon(
        dsoParty.toProtoPrimitive,
        sv1Backend.getDsoInfo().svParty.toProtoPrimitive,
        beneficiary.toProtoPrimitive,
        new splice.types.Round(roundNumber),
        weight,
      ).create
    )
}
