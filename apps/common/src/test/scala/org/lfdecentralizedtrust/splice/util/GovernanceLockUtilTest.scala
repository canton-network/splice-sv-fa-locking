package org.lfdecentralizedtrust.splice.util

import cats.data.NonEmptyList
import com.digitalasset.canton.BaseTest
import org.lfdecentralizedtrust.splice.codegen.java.da.time.types.RelTime
import org.lfdecentralizedtrust.splice.codegen.java.splice.amulet.LockedAmulet
import org.lfdecentralizedtrust.splice.codegen.java.splice.governancelock as gl
import org.scalatest.wordspec.AnyWordSpec

import java.time.Instant
import java.util.Optional
import scala.jdk.CollectionConverters.*
import scala.jdk.OptionConverters.*

class GovernanceLockUtilTest extends AnyWordSpec with BaseTest {
  private val glu = GovernanceLockUtil

  private val provider = "provider::1220aaaa"
  private val dso = "dso::1220dddd"
  private val owner = "owner::1220bbbb"
  private val targetOwner = "target::1220cccc"
  private val alice = "alice::1220alice"
  private val bob = "bob::1220bob"
  private val charlie = "charlie::1220charlie"
  private val dave = "dave::1220dave"
  private val featuredApp = new gl.governancelockkind.GLK_FeaturedApp(provider)
  private val provisionalFeaturedApp =
    new gl.governancelockkind.GLK_ProvisionalFeaturedApp(provider)
  private val superValidator = new gl.governancelockkind.GLK_SuperValidatorRightsOwner("sv1")

  private def controllers(
      cs: Option[Seq[Seq[String]]]
  ): Optional[gl.controllers.ControllersSpecification] =
    cs.map(cs => new gl.controllers.ControllersSpecification(cs.map(_.asJava).asJava)).toJava

  private def fullSpec(
      kind: gl.GovernanceLockKind,
      unlockControllers: Option[Seq[Seq[String]]],
      substitutionControllers: Option[Seq[Seq[String]]],
      vestingControllers: Option[Seq[Seq[String]]],
  ): gl.FullLockSpecification =
    new gl.FullLockSpecification(
      kind,
      (unlockControllers, substitutionControllers, vestingControllers) match {
        case (None, None, None) => Optional.empty()
        case _ =>
          Optional.of(
            new gl.controllers.GovernanceLockControllers(
              controllers(unlockControllers),
              controllers(substitutionControllers),
              controllers(vestingControllers),
            )
          )
      },
    )

  private def vestingSpec(
      kind: gl.GovernanceLockKind,
      vestingControllers: Option[Seq[Seq[String]]],
  ): gl.VestingLockSpecification =
    new gl.VestingLockSpecification(
      kind,
      new RelTime(1_000_000),
      Instant.EPOCH,
      controllers(vestingControllers),
    )

  private def spec(
      kind: gl.GovernanceLockKind,
      vesting: Boolean,
      unlockControllers: Option[Seq[Seq[String]]],
      substitutionControllers: Option[Seq[Seq[String]]],
      vestingControllers: Option[Seq[Seq[String]]],
  ): gl.GovernanceLockSpecification =
    if (vesting)
      new gl.governancelockspecification.GLS_VestingLock(vestingSpec(kind, vestingControllers))
    else
      new gl.governancelockspecification.GLS_FullLock(
        fullSpec(kind, unlockControllers, substitutionControllers, vestingControllers)
      )

  "specificationTypeAndSubject" should {
    "encode every kind of full lock" in {
      glu.specificationTypeAndSubject(spec(featuredApp, false, None, None, None)) shouldBe
        (glu.StoreTypeAndKind(glu.StoreType.Full, glu.StoreKind.FeaturedApp), provider)
      glu.specificationTypeAndSubject(
        spec(provisionalFeaturedApp, false, None, None, None)
      ) shouldBe
        (glu.StoreTypeAndKind(glu.StoreType.Full, glu.StoreKind.ProvisionalFeaturedApp), provider)
      glu.specificationTypeAndSubject(spec(superValidator, false, None, None, None)) shouldBe
        (glu.StoreTypeAndKind(glu.StoreType.Full, glu.StoreKind.SuperValidator), "sv1")
    }

    "encode every kind of vesting lock" in {
      glu.specificationTypeAndSubject(spec(featuredApp, true, None, None, None)) shouldBe
        (glu.StoreTypeAndKind(glu.StoreType.Vesting, glu.StoreKind.FeaturedApp), provider)
      glu.specificationTypeAndSubject(spec(provisionalFeaturedApp, true, None, None, None)) shouldBe
        (glu.StoreTypeAndKind(
          glu.StoreType.Vesting,
          glu.StoreKind.ProvisionalFeaturedApp,
        ), provider)
      glu.specificationTypeAndSubject(spec(superValidator, true, None, None, None)) shouldBe
        (glu.StoreTypeAndKind(glu.StoreType.Vesting, glu.StoreKind.SuperValidator), "sv1")
    }
  }

  private def lock(
      kind: gl.GovernanceLockKind,
      vesting: Boolean,
      lockOwner: String,
      unlockControllers: Option[Seq[Seq[String]]],
      substitutionControllers: Option[Seq[Seq[String]]],
      vestingControllers: Option[Seq[Seq[String]]],
  ): gl.GovernanceLock =
    new gl.GovernanceLock(
      dso,
      lockOwner,
      new java.math.BigDecimal(10),
      new LockedAmulet.ContractId("cid"),
      spec(kind, vesting, unlockControllers, substitutionControllers, vestingControllers),
      Optional.empty(),
      Instant.EPOCH,
    )

  private def substitution(
      kind: gl.GovernanceLockKind,
      vesting: Boolean,
      proposers: NonEmptyList[String],
      unlockControllers: Option[Seq[Seq[String]]],
      substitutionControllers: Option[Seq[Seq[String]]],
      vestingControllers: Option[Seq[Seq[String]]],
  ): gl.substitution.GovernanceLockSubstitution =
    new gl.substitution.GovernanceLockSubstitution(
      new gl.GovernanceLockKey(
        dso,
        targetOwner,
        spec(kind, vesting, unlockControllers, substitutionControllers, vestingControllers),
      ),
      proposers.head,
      new java.math.BigDecimal(10),
      Optional.empty(),
      Instant.EPOCH,
      Instant.EPOCH,
      Optional.empty(),
      Optional.of(proposers.toList.asJava),
      Optional.empty(),
      Optional.empty(),
    )

  private def transfer(
      kind: gl.GovernanceLockKind,
      vesting: Boolean,
      receiver: String,
      proposers: List[String],
      unlockControllers: Option[Seq[Seq[String]]],
      substitutionControllers: Option[Seq[Seq[String]]],
      vestingControllers: Option[Seq[Seq[String]]],
  ): gl.transfer.GovernanceLockTransfer =
    new gl.transfer.GovernanceLockTransfer(
      new gl.GovernanceLockKey(
        dso,
        owner,
        spec(kind, vesting, unlockControllers, substitutionControllers, vestingControllers),
      ),
      receiver,
      new java.math.BigDecimal(10),
      Instant.EPOCH,
      Instant.EPOCH,
      if (proposers.nonEmpty) Optional.of(proposers.asJava) else Optional.empty(),
      Optional.empty(),
      Optional.empty(),
      Optional.empty(),
    )

  private def unlock(
      kind: gl.GovernanceLockKind,
      proposers: List[String],
      unlockControllers: Option[Seq[Seq[String]]],
  ): gl.unlock.UnlockProposal =
    new gl.unlock.UnlockProposal(
      new gl.unlock.UnlockProposalSpecification(
        dso,
        owner,
        fullSpec(kind, unlockControllers, None, None),
        new java.math.BigDecimal(10),
        Instant.EPOCH,
      ),
      proposers.asJava,
      Map.empty.asJava,
      Instant.EPOCH,
      Instant.EPOCH,
      Optional.empty(),
    )

  private def withdraw(
      kind: gl.GovernanceLockKind,
      proposers: List[String],
      vestingControllers: Option[Seq[Seq[String]]],
  ): gl.withdraw.WithdrawVestedFundsProposal =
    new gl.withdraw.WithdrawVestedFundsProposal(
      new gl.withdraw.WithdrawVestedFundsSpecification(
        dso,
        owner,
        vestingSpec(kind, vestingControllers),
        Instant.EPOCH,
      ),
      proposers.asJava,
      Map.empty.asJava,
      Instant.EPOCH,
      Instant.EPOCH,
      Optional.empty(),
    )

  private val customControllers: (
      Option[Seq[Seq[String]]],
      Option[Seq[Seq[String]]],
      Option[Seq[Seq[String]]],
  ) = (Some(Seq(Seq(alice, bob))), Some(Seq(Seq(bob, charlie))), Some(Seq(Seq(charlie, dave))))

  private def getControllers(controllers: Option[Seq[Seq[String]]]): Seq[String] =
    controllers.fold(Seq.empty[String])(_.flatten)

  "governanceLockInformees lists and deduplicates the correct parties" in {
    Seq((None, None, None), customControllers).foreach {
      case (unlockControllers, substitutionControllers, vestingControllers) =>
        def expectedCustomControllers(vesting: Boolean): Seq[String] =
          if (vesting) getControllers(vestingControllers)
          else
            getControllers(unlockControllers) ++
              getControllers(substitutionControllers) ++
              getControllers(vestingControllers)

        Seq(owner, provider).foreach { owner =>
          Seq(true, false).foreach { sv =>
            val (kind, expectedProvider) =
              if (sv) (superValidator, None) else (featuredApp, Some(provider))

            Seq(true, false).foreach { vesting =>
              withClue(s"owner: $owner, sv: $sv, vesting: $vesting") {
                glu.governanceLockInformees(
                  lock(
                    kind,
                    vesting,
                    owner,
                    unlockControllers,
                    substitutionControllers,
                    vestingControllers,
                  )
                ) shouldBe
                  (Seq(owner) ++ expectedProvider ++ expectedCustomControllers(vesting)).distinct
              }
            }
          }
        }
    }
  }

  "substitutionInformees lists and deduplicates the correct parties" in {
    Seq((None, None, None), customControllers).foreach {
      case (unlockControllers, substitutionControllers, vestingControllers) =>
        def expectedCustomControllers(vesting: Boolean): Seq[String] =
          if (vesting) getControllers(vestingControllers)
          else getControllers(substitutionControllers)

        Seq(
          NonEmptyList.one(owner),
          NonEmptyList.one(targetOwner),
          NonEmptyList.of(owner, targetOwner, alice, bob, charlie),
        ).foreach { proposers =>
          Seq(true, false).foreach { sv =>
            val (kind, expectedProvider) =
              if (sv) (superValidator, None) else (featuredApp, Some(provider))

            Seq(true, false).foreach { vesting =>
              withClue(s"proposers: $proposers, sv: $sv, vesting: $vesting") {
                glu.substitutionInformees(
                  substitution(
                    kind,
                    vesting,
                    proposers,
                    unlockControllers,
                    substitutionControllers,
                    vestingControllers,
                  )
                ) shouldBe
                  (Seq(proposers.head, targetOwner) ++
                    expectedProvider ++
                    proposers.tail ++
                    expectedCustomControllers(vesting)).distinct
              }
            }
          }
        }
    }
  }

  "transferInformees lists and deduplicates the correct parties" in {
    Seq((None, None, None), customControllers).foreach {
      case (unlockControllers, substitutionControllers, vestingControllers) =>
        def expectedCustomControllers(vesting: Boolean): Seq[String] =
          if (vesting) getControllers(vestingControllers)
          else getControllers(substitutionControllers)

        Seq(targetOwner, alice).foreach { receiver =>
          Seq(
            List.empty[String],
            List(receiver),
            List(receiver, alice, bob, charlie),
          ).foreach { proposers =>
            Seq(true, false).foreach { sv =>
              val kind = if (sv) superValidator else featuredApp

              Seq(true, false).foreach { vesting =>
                withClue(
                  s"receiver: $receiver, proposers: $proposers, sv: $sv, vesting: $vesting"
                ) {
                  glu.transferInformees(
                    transfer(
                      kind,
                      vesting,
                      receiver,
                      proposers,
                      unlockControllers,
                      substitutionControllers,
                      vestingControllers,
                    )
                  ) shouldBe
                    (Seq(owner, receiver) ++ proposers ++ expectedCustomControllers(
                      vesting
                    )).distinct
                }
              }
            }
          }
        }
    }
  }

  "unlockInformees lists and deduplicates the correct parties" in {
    Seq(None, customControllers._1).foreach { unlockControllers =>
      val expectedCustomControllers = getControllers(unlockControllers)

      Seq(owner, charlie).foreach { proposer =>
        Seq(true, false).foreach { sv =>
          val (kind, expectedProvider) =
            if (sv) (superValidator, None) else (featuredApp, Some(provider))

          withClue(s"proposer: $proposer, sv: $sv") {
            glu.unlockInformees(unlock(kind, List(proposer), unlockControllers)) shouldBe
              (Seq(owner, proposer) ++
                expectedProvider ++
                expectedCustomControllers).distinct
          }
        }
      }
    }
  }

  "withdrawInformees lists and deduplicates the correct parties" in {
    Seq(None, customControllers._1).foreach { vestingControllers =>
      val expectedCustomControllers = getControllers(vestingControllers)

      Seq(owner, bob).foreach { proposer =>
        Seq(true, false).foreach { sv =>
          val (kind, expectedProvider) =
            if (sv) (superValidator, None) else (featuredApp, Some(provider))

          withClue(s"proposer: $proposer, sv: $sv") {
            glu.withdrawInformees(withdraw(kind, List(proposer), vestingControllers)) shouldBe
              (Seq(owner, proposer) ++
                expectedProvider ++
                expectedCustomControllers).distinct
          }
        }
      }
    }
  }
}
