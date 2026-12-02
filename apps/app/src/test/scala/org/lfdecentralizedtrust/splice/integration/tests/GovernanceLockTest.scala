package org.lfdecentralizedtrust.splice.integration.tests

import com.digitalasset.canton.topology.PartyId
import org.lfdecentralizedtrust.splice.codegen.java.da.time.types.RelTime
import org.lfdecentralizedtrust.splice.codegen.java.splice.api.token.{
  metadatav1,
  transferinstructionv1 as tiv1,
  transferinstructionv2 as tiv2,
}
import org.lfdecentralizedtrust.splice.codegen.java.splice.governancelock as gl
import org.lfdecentralizedtrust.splice.console.LedgerApiExtensions.RichPartyId
import org.lfdecentralizedtrust.splice.console.ParticipantClientReference
import org.lfdecentralizedtrust.splice.integration.tests.SpliceTests.SpliceTestConsoleEnvironment
import org.lfdecentralizedtrust.splice.util.{ChoiceContextWithDisclosures, GovernanceLockUtil}
import org.lfdecentralizedtrust.tokenstandard.transferinstruction

import java.time.{Duration, Instant}
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.concurrent.TimeUnit
import scala.jdk.OptionConverters.*

trait GovernanceLockTest extends TokenStandardTest {
  private val lockCipPrefix = "cip-127"
  private val lockMemoPrefix = s"$lockCipPrefix/memo:"

  // Same as `defaultGovernanceLockMinimumLockAmount` in Daml.
  protected val minimumLockAmount = BigDecimal(10000.0)

  private def durationToRelTime(d: Duration): RelTime =
    new RelTime(TimeUnit.NANOSECONDS.toMicros(d.toNanos))

  private def instantToMicros(i: Instant): Long = ChronoUnit.MICROS.between(Instant.EPOCH, i)

  private def formatInstant(i: Instant): String =
    DateTimeFormatter.ISO_INSTANT.format(i.truncatedTo(ChronoUnit.MICROS))

  sealed abstract class LockRequest[A](
      val request: String,
      val memoEntries: A => List[(String, String)],
  )
  case object CreateLock
      extends LockRequest[Unit](GovernanceLockUtil.Memo.createLockRequest, _ => Nil)
  case object UnlockAndStartVesting
      extends LockRequest[(BigDecimal, Instant)](
        GovernanceLockUtil.Memo.unlockRequest,
        { case (unlockAmount, vestingStartTime) =>
          List(
            "unlock-amount" -> unlockAmount.toString,
            "vesting-start-time" -> formatInstant(vestingStartTime),
          )
        },
      )
  case object WithdrawVestedFunds
      extends LockRequest[(Instant, RelTime, Instant)](
        GovernanceLockUtil.Memo.withdrawRequest,
        { case (vestedUntilTime, vestingPeriod, vestingEndTime) =>
          List(
            "vested-until-time" -> formatInstant(vestedUntilTime),
            GovernanceLockUtil.Memo.vestingDurationKey -> vestingPeriod.microseconds.toString,
            GovernanceLockUtil.Memo.vestingEndTimeKey -> instantToMicros(vestingEndTime).toString,
          )
        },
      )

  type SubstituteLockData =
    (GovernanceLockUtil.LockStatus, PartyId, Option[RelTime], Option[Instant])

  case object SubstituteLock
      extends LockRequest[SubstituteLockData](
        GovernanceLockUtil.Memo.substituteRequest,
        { case (lockStatus, targetLockOwner, vestingPeriod, vestingEndTime) =>
          List(
            GovernanceLockUtil.Memo.lockStatusKey -> lockStatus.status,
            "target-lock-owner" -> targetLockOwner.toProtoPrimitive,
          ) ++
            vestingPeriod.map(t =>
              (GovernanceLockUtil.Memo.vestingDurationKey, t.microseconds.toString)
            ) ++
            vestingEndTime.map(t =>
              (GovernanceLockUtil.Memo.vestingEndTimeKey, instantToMicros(t).toString)
            )
        },
      )

  type TransferLockData =
    (GovernanceLockUtil.LockStatus, PartyId, BigDecimal, Option[RelTime], Option[Instant])

  case object TransferLock
      extends LockRequest[TransferLockData](
        GovernanceLockUtil.Memo.transferRequest,
        { case (lockStatus, newLockOwner, transferAmount, vestingPeriod, vestingEndTime) =>
          List(
            GovernanceLockUtil.Memo.lockStatusKey -> lockStatus.status,
            "new-lock-owner" -> newLockOwner.toProtoPrimitive,
            "transfer-amount" -> transferAmount.toString,
          ) ++
            vestingPeriod.map(t =>
              (GovernanceLockUtil.Memo.vestingDurationKey, t.microseconds.toString)
            ) ++
            vestingEndTime.map(t =>
              (GovernanceLockUtil.Memo.vestingEndTimeKey, instantToMicros(t).toString)
            )
        },
      )

  private def makeLockMemo(entries: List[(String, String)]): String =
    lockMemoPrefix + entries.map { case (k, v) => s"$k=$v" }.mkString("&")

  private def commonLockMemoEntries(
      lockKind: GovernanceLockUtil.LockKind,
      lockSubject: String,
  ): List[(String, String)] = List("lock-kind" -> lockKind.kind, "lock-subject" -> lockSubject)

  def makeInputLockMemo[A](
      lockRequest: LockRequest[A],
      lockKind: GovernanceLockUtil.LockKind,
      lockSubject: String,
  )(data: A): String =
    makeLockMemo(
      List("request" -> lockRequest.request) ++
        commonLockMemoEntries(lockKind, lockSubject) ++
        lockRequest.memoEntries(data)
    )

  def makeOutputLockMemo(
      lockKind: GovernanceLockUtil.LockKind,
      lockSubject: String,
      lockStatus: GovernanceLockUtil.LockStatus,
  ): String =
    makeLockMemo(
      commonLockMemoEntries(lockKind, lockSubject) ++
        Map(GovernanceLockUtil.Memo.lockStatusKey -> lockStatus.status)
    )

  /** The memo of a pending transfer of a lock that is not vesting */
  def makeAcceptTransferLockMemo(
      lockKind: GovernanceLockUtil.LockKind,
      lockSubject: String,
  ): String =
    makeLockMemo(
      List("request" -> "accept-to-transfer-lock") ++
        commonLockMemoEntries(lockKind, lockSubject) ++
        Map(GovernanceLockUtil.Memo.lockStatusKey -> GovernanceLockUtil.LockStatus.Locked.status)
    )

  // Using a Map so order doesn't matter when comparing below
  private def extractLockMemoEntries(memo: String): Map[String, String] =
    GovernanceLockUtil.Memo.parseFields(memo).getOrElse(Map.empty)

  def isVestingLock(lock: gl.GovernanceLock): Boolean =
    GovernanceLockUtil.getVestingLockSpecification(lock).isDefined

  def vestingLockSpecification(
      lock: gl.GovernanceLock
  ): gl.VestingLockSpecification =
    GovernanceLockUtil.getVestingLockSpecification(lock).value

  def compareLockMemo(actual: String, expected: String) = {
    val actualEntries = extractLockMemoEntries(actual)
    val expectedEntries = extractLockMemoEntries(expected)

    actualEntries shouldBe expectedEntries withClue s"actual: $actual, expected: $expected"
  }

  trait TransferValues[T] {
    def sender(transfer: T): String
    def receiver(transfer: T): String
    def amount(transfer: T): BigDecimal
    def meta(transfer: T): metadatav1.Metadata
  }

  object TransferValues {
    implicit val transferValuesV1: TransferValues[tiv1.TransferInstructionView] =
      new TransferValues[tiv1.TransferInstructionView] {
        def sender(transfer: tiv1.TransferInstructionView): String =
          transfer.transfer.sender
        def receiver(transfer: tiv1.TransferInstructionView): String =
          transfer.transfer.receiver
        def amount(transfer: tiv1.TransferInstructionView): BigDecimal =
          BigDecimal(transfer.transfer.amount)
        def meta(transfer: tiv1.TransferInstructionView): metadatav1.Metadata =
          transfer.transfer.meta
      }

    implicit val transferValuesV2: TransferValues[tiv2.TransferInstructionView] =
      new TransferValues[tiv2.TransferInstructionView] {
        def sender(transfer: tiv2.TransferInstructionView): String =
          transfer.transfer.sender.owner.toScala.value
        def receiver(transfer: tiv2.TransferInstructionView): String =
          transfer.transfer.receiver.owner.toScala.value
        def amount(transfer: tiv2.TransferInstructionView): BigDecimal =
          BigDecimal(transfer.transfer.amount)
        def meta(transfer: tiv2.TransferInstructionView): metadatav1.Metadata =
          transfer.transfer.meta
      }
  }

  sealed abstract class TokenStandardOps[CId, View](val version: Int)(implicit
      val transferValues: TransferValues[View]
  ) {
    def executeTransfer(
        participant: ParticipantClientReference,
        sender: RichPartyId,
        receiver: PartyId,
        amount: BigDecimal,
        description: Option[String],
        wait: Boolean = true,
    )(implicit env: SpliceTestConsoleEnvironment): Unit

    def acceptTransfer(
        participant: ParticipantClientReference,
        receiver: RichPartyId,
        cid: CId,
    )(implicit env: SpliceTestConsoleEnvironment): Unit

    def rejectTransfer(
        participant: ParticipantClientReference,
        receiver: RichPartyId,
        cid: CId,
    )(implicit env: SpliceTestConsoleEnvironment): Unit

    def withdrawTransfer(
        participant: ParticipantClientReference,
        receiver: RichPartyId,
        cid: CId,
    )(implicit env: SpliceTestConsoleEnvironment): Unit

    def listTransfers(
        participant: ParticipantClientReference,
        party: PartyId,
    ): Seq[(CId, View)]

    def getAcceptContext(cid: CId)(implicit
        env: SpliceTestConsoleEnvironment
    ): ChoiceContextWithDisclosures

    def getRejectContext(cid: CId)(implicit
        env: SpliceTestConsoleEnvironment
    ): ChoiceContextWithDisclosures

    def getWithdrawContext(cid: CId)(implicit
        env: SpliceTestConsoleEnvironment
    ): ChoiceContextWithDisclosures

    private def defaultIsValid(receiver: PartyId, existingCids: Set[CId]): (CId, View) => Boolean =
      (cid, view) =>
        transferValues.receiver(view) == receiver.toProtoPrimitive && !existingCids.contains(cid)

    private def transferAndList(
        actClue: String,
        checkClue: String,
        participant: ParticipantClientReference,
        owner: RichPartyId,
        amount: BigDecimal,
        description: String,
        wait: Boolean,
        isValid: (CId, View) => Boolean,
    )(implicit env: SpliceTestConsoleEnvironment): Seq[(CId, View)] =
      actAndCheck(
        actClue,
        executeTransfer(
          participant,
          owner,
          GovernanceLockUtil.lockManagerParty,
          amount,
          description = Some(description),
          wait = wait,
        ),
      )(
        checkClue,
        _ => listTransfers(participant, owner.partyId).filter(isValid.tupled),
      )._2

    final def createGovernanceLock(
        participant: ParticipantClientReference,
        owner: RichPartyId,
        lockKind: GovernanceLockUtil.LockKind,
        lockSubject: String,
        amount: BigDecimal,
    )(implicit env: SpliceTestConsoleEnvironment): CId = {
      // `owner` may already have pending instructions, so only look at new ones
      val existingCids = listTransfers(participant, owner.partyId).map(_._1).toSet

      transferAndList(
        "the owner creates the GovernanceLock",
        "a GovernanceLock is now the pending TransferInstruction",
        participant,
        owner,
        amount,
        makeInputLockMemo(CreateLock, lockKind, lockSubject)(()),
        wait = true,
        defaultIsValid(GovernanceLockUtil.lockManagerParty, existingCids),
      ).loneElement._1
    }

    private def atMostOneVestingLock(locks: Seq[(CId, View)]): Option[(CId, View)] =
      locks match {
        case Seq() => None
        case Seq(cid) => Some(cid)
        case many => fail(s"Expected at most one vesting lock, got $many")
      }

    final def unlockGovernanceLock(
        participant: ParticipantClientReference,
        owner: RichPartyId,
        lockKind: GovernanceLockUtil.LockKind,
        lockSubject: String,
        unlockAmount: BigDecimal,
        vestingStartTime: Instant,
        isValid: View => Boolean = _ => true,
    )(implicit env: SpliceTestConsoleEnvironment): Option[(CId, View)] = {
      // `owner` may already have pending instructions, so only look at new ones
      val existingCids = listTransfers(participant, owner.partyId).map(_._1).toSet

      atMostOneVestingLock(
        transferAndList(
          "the owner unlocks the GovernanceLock",
          "a vesting lock is now the pending TransferInstruction",
          participant,
          owner,
          0,
          makeInputLockMemo(UnlockAndStartVesting, lockKind, lockSubject)(
            (unlockAmount, vestingStartTime)
          ),
          wait = false,
          (cid, view) =>
            defaultIsValid(GovernanceLockUtil.lockManagerParty, existingCids)(cid, view) &&
              isValid(view),
        )
      )
    }

    final def withdrawVestingLock(
        participant: ParticipantClientReference,
        owner: RichPartyId,
        lockKind: GovernanceLockUtil.LockKind,
        lockSubject: String,
        vestingLock: gl.GovernanceLock,
        vestedUntilTime: Instant,
    )(implicit env: SpliceTestConsoleEnvironment): Option[(CId, View)] =
      atMostOneVestingLock(
        transferAndList(
          "the owner withdraws the vesting lock",
          "at most one new vesting lock is created",
          participant,
          owner,
          0,
          makeInputLockMemo(WithdrawVestedFunds, lockKind, lockSubject)(
            (
              vestedUntilTime,
              vestingLockSpecification(vestingLock).vestingPeriod,
              vestingLockSpecification(vestingLock).endTime,
            )
          ),
          wait = false,
          (_, _) => true,
        )
      )

    final class SubstituteLock(data: SubstituteLockData) {
      final def apply(
          participant: ParticipantClientReference,
          owner: RichPartyId,
          lockKind: GovernanceLockUtil.LockKind,
          lockSubject: String,
          substitutionAmount: BigDecimal,
      )(implicit env: SpliceTestConsoleEnvironment): CId = {
        val (_, targetLockOwner, _, _) = data
        // `owner` may already have pending instructions, so only look at new ones
        val existingCids = listTransfers(participant, owner.partyId).map(_._1).toSet

        transferAndList(
          "the owner proposes the substitution",
          "the substitution is now a pending TransferInstruction to the owner of the target lock",
          participant,
          owner,
          substitutionAmount,
          makeInputLockMemo(SubstituteLock, lockKind, lockSubject)(data),
          // A substitution proposed by the owner of the target lock locks no funds,
          // so no input holding is archived
          wait = owner.partyId != targetLockOwner,
          defaultIsValid(targetLockOwner, existingCids),
        ).loneElement._1
      }
    }

    /** Propose a substitution of a GovernanceLock */
    def substituteGovernanceLock(lock: gl.GovernanceLock) =
      new SubstituteLock(
        (
          GovernanceLockUtil.LockStatus.Locked,
          PartyId.tryFromProtoPrimitive(lock.owner),
          None,
          None,
        )
      )

    /** Propose a substitution of a vesting GovernanceLock with the given attributes */
    def substituteVestingLock(owner: PartyId, vestingPeriod: Duration, vestingEndTime: Instant) =
      new SubstituteLock(
        (
          GovernanceLockUtil.LockStatus.Vesting,
          owner,
          Some(durationToRelTime(vestingPeriod)),
          Some(vestingEndTime),
        )
      )

    /** Propose a substitution of a vesting GovernanceLock */
    def substituteVestingLock(lock: gl.GovernanceLock) =
      new SubstituteLock(
        (
          GovernanceLockUtil.LockStatus.Vesting,
          PartyId.tryFromProtoPrimitive(lock.owner),
          Some(vestingLockSpecification(lock).vestingPeriod),
          Some(vestingLockSpecification(lock).endTime),
        )
      )

    final class TransferLock(makeData: (PartyId, BigDecimal) => TransferLockData) {
      final def apply(
          participant: ParticipantClientReference,
          owner: RichPartyId,
          lockKind: GovernanceLockUtil.LockKind,
          lockSubject: String,
          newLockOwner: PartyId,
          transferAmount: BigDecimal,
      )(implicit env: SpliceTestConsoleEnvironment): CId = {
        // `owner` may already have pending instructions, so only look at new ones
        val existingCids = listTransfers(participant, owner.partyId).map(_._1).toSet

        transferAndList(
          "the owner proposes the lock transfer",
          "the lock transfer is now a pending TransferInstruction to the new owner",
          participant,
          owner,
          0,
          makeInputLockMemo(TransferLock, lockKind, lockSubject)(
            makeData(newLockOwner, transferAmount)
          ),
          // A lock transfer proposal moves no funds, so no input holding is archived
          wait = false,
          defaultIsValid(newLockOwner, existingCids),
        ).loneElement._1
      }
    }

    /** Propose a transfer of a GovernanceLock */
    final def transferGovernanceLock =
      new TransferLock((newLockOwner, transferAmount) =>
        (GovernanceLockUtil.LockStatus.Locked, newLockOwner, transferAmount, None, None)
      )

    /** Propose a transfer of a vesting GovernanceLock */
    final def transferVestingLock(vestingPeriod: Duration, vestingEndTime: Instant) =
      new TransferLock((newLockOwner, transferAmount) =>
        (
          GovernanceLockUtil.LockStatus.Vesting,
          newLockOwner,
          transferAmount,
          Some(durationToRelTime(vestingPeriod)),
          Some(vestingEndTime),
        )
      )

    /** Propose a transfer of part of a vesting GovernanceLock, keeping its
      * vesting schedule
      */
    final def transferVestingLock(lock: gl.GovernanceLock) =
      new TransferLock((newLockOwner, transferAmount) =>
        (
          GovernanceLockUtil.LockStatus.Vesting,
          newLockOwner,
          transferAmount,
          Some(vestingLockSpecification(lock).vestingPeriod),
          Some(vestingLockSpecification(lock).endTime),
        )
      )
  }

  object tsv1Operations
      extends TokenStandardOps[
        tiv1.TransferInstruction.ContractId,
        tiv1.TransferInstructionView,
      ](1) {
    def executeTransfer(
        participant: ParticipantClientReference,
        sender: RichPartyId,
        receiver: PartyId,
        amount: BigDecimal,
        description: Option[String],
        wait: Boolean = true,
    )(implicit env: SpliceTestConsoleEnvironment): Unit =
      executeTransferViaTokenStandardV1(
        participant,
        sender,
        receiver,
        amount,
        transferinstruction.v1.definitions.TransferFactoryWithChoiceContext.TransferKind.Offer,
        description = description,
        wait = wait,
      )

    def acceptTransfer(
        participant: ParticipantClientReference,
        receiver: RichPartyId,
        cid: tiv1.TransferInstruction.ContractId,
    )(implicit env: SpliceTestConsoleEnvironment): Unit =
      acceptTransferInstructionV1(participant, receiver, cid)

    def rejectTransfer(
        participant: ParticipantClientReference,
        receiver: RichPartyId,
        cid: tiv1.TransferInstruction.ContractId,
    )(implicit env: SpliceTestConsoleEnvironment): Unit =
      rejectTransferInstructionV1(participant, receiver, cid)

    def withdrawTransfer(
        participant: ParticipantClientReference,
        receiver: RichPartyId,
        cid: tiv1.TransferInstruction.ContractId,
    )(implicit env: SpliceTestConsoleEnvironment): Unit =
      withdrawTransferInstructionV1(participant, receiver, cid)

    def listTransfers(participant: ParticipantClientReference, party: PartyId) =
      listTransferInstructions(participant, party)

    def getAcceptContext(cid: tiv1.TransferInstruction.ContractId)(implicit
        env: SpliceTestConsoleEnvironment
    ): ChoiceContextWithDisclosures =
      sv1ScanBackend.getTransferInstructionAcceptContext(cid)

    def getRejectContext(cid: tiv1.TransferInstruction.ContractId)(implicit
        env: SpliceTestConsoleEnvironment
    ): ChoiceContextWithDisclosures =
      sv1ScanBackend.getTransferInstructionRejectContext(cid)

    def getWithdrawContext(cid: tiv1.TransferInstruction.ContractId)(implicit
        env: SpliceTestConsoleEnvironment
    ): ChoiceContextWithDisclosures =
      sv1ScanBackend.getTransferInstructionWithdrawContext(cid)
  }

  object tsv2Operations
      extends TokenStandardOps[
        tiv2.TransferInstruction.ContractId,
        tiv2.TransferInstructionView,
      ](2) {
    def executeTransfer(
        participant: ParticipantClientReference,
        sender: RichPartyId,
        receiver: PartyId,
        amount: BigDecimal,
        description: Option[String],
        wait: Boolean = true,
    )(implicit env: SpliceTestConsoleEnvironment): Unit =
      executeTransferViaTokenStandardV2(
        participant,
        sender,
        receiver,
        amount,
        transferinstruction.v2.definitions.TransferFactoryWithChoiceContext.TransferKind.Offer,
        description = description,
        wait = wait,
      )

    def acceptTransfer(
        participant: ParticipantClientReference,
        receiver: RichPartyId,
        cid: tiv2.TransferInstruction.ContractId,
    )(implicit env: SpliceTestConsoleEnvironment): Unit =
      acceptTransferInstructionV2(participant, receiver, cid)

    def rejectTransfer(
        participant: ParticipantClientReference,
        receiver: RichPartyId,
        cid: tiv2.TransferInstruction.ContractId,
    )(implicit env: SpliceTestConsoleEnvironment): Unit =
      rejectTransferInstructionV2(participant, receiver, cid)

    def withdrawTransfer(
        participant: ParticipantClientReference,
        receiver: RichPartyId,
        cid: tiv2.TransferInstruction.ContractId,
    )(implicit env: SpliceTestConsoleEnvironment): Unit =
      withdrawTransferInstructionV2(participant, receiver, cid)

    def listTransfers(participant: ParticipantClientReference, party: PartyId) =
      listTransferInstructionsV2(participant, party)

    def getAcceptContext(cid: tiv2.TransferInstruction.ContractId)(implicit
        env: SpliceTestConsoleEnvironment
    ): ChoiceContextWithDisclosures =
      sv1ScanBackend.getTransferInstructionAcceptContextV2(cid)

    def getRejectContext(cid: tiv2.TransferInstruction.ContractId)(implicit
        env: SpliceTestConsoleEnvironment
    ): ChoiceContextWithDisclosures =
      sv1ScanBackend.getTransferInstructionRejectContextV2(cid)

    def getWithdrawContext(cid: tiv2.TransferInstruction.ContractId)(implicit
        env: SpliceTestConsoleEnvironment
    ): ChoiceContextWithDisclosures =
      sv1ScanBackend.getTransferInstructionWithdrawContextV2(cid)
  }
}
