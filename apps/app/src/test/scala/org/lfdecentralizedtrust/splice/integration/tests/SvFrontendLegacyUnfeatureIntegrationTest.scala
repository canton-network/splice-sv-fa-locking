package org.lfdecentralizedtrust.splice.integration.tests

import com.digitalasset.canton.topology.PartyId
import com.digitalasset.canton.topology.admin.grpc.TopologyStoreId
import org.lfdecentralizedtrust.splice.codegen.java.splice.dsorules.actionrequiringconfirmation.ARC_DsoRules
import org.lfdecentralizedtrust.splice.codegen.java.splice.dsorules.dsorules_actionrequiringconfirmation.SRARC_RevokeFeaturedAppRight
import org.lfdecentralizedtrust.splice.config.ConfigTransforms
import org.lfdecentralizedtrust.splice.environment.DarResources
import org.lfdecentralizedtrust.splice.integration.EnvironmentDefinition
import org.lfdecentralizedtrust.splice.util.*
import org.openqa.selenium.By

// Until splice-dso-governance 0.1.33 is vetted, the SV UI keeps creating
// unfeature votes that name the right's contract id.
// TODO(canton-network/splice-sv-fa-locking#321): delete this suite together
// with the contract-id unfeature vote.
@org.lfdecentralizedtrust.splice.util.scalatesttags.NoDamlCompatibilityCheck
class SvFrontendLegacyUnfeatureIntegrationTest
    extends FrontendIntegrationTest("sv1")
    with FrontendLoginUtil
    with SvFrontendTestUtil
    with WalletTestUtil {

  override def environmentDefinition: SpliceEnvironmentDefinition =
    EnvironmentDefinition
      .simpleTopology1Sv(this.getClass.getSimpleName)
      .addConfigTransforms((_, config) =>
        // splice-dso-governance 0.1.32 with the package versions it depends on.
        ConfigTransforms.updateAllSvAppFoundDsoConfigs_(c =>
          c.copy(initialPackageConfig =
            c.initialPackageConfig.copy(
              amuletVersion = DarResources.amulet_0_1_26.metadata.version.toString,
              amuletNameServiceVersion =
                DarResources.amuletNameService_0_1_27.metadata.version.toString,
              dsoGovernanceVersion = DarResources.dsoGovernance_0_1_32.metadata.version.toString,
              walletVersion = DarResources.wallet_0_1_27.metadata.version.toString,
              walletPaymentsVersion = DarResources.walletPayments_0_1_26.metadata.version.toString,
            )
          )
        )(config)
      )

  "The SV UI" should {
    "create a contract-id unfeature vote while 0.1.33 is not vetted" in { implicit env =>
      // sv1's participant can still vet 0.1.33 from an earlier suite until
      // sv1's package vetting trigger unvets it.
      clue("sv1 doesn't vet splice-dso-governance 0.1.33") {
        eventually() {
          sv1Backend.participantClient.topology.vetted_packages
            .list(
              Some(TopologyStoreId.Synchronizer(decentralizedSynchronizerId)),
              filterParticipant = sv1Backend.participantClient.id.filterString,
            )
            .flatMap(_.item.packages.map(_.packageId)) should not contain
            DarResources.dsoGovernance_0_1_33.packageId
        }
      }
      onboardWalletUser(aliceWalletClient, aliceValidatorBackend)
      grantFeaturedAppRight(aliceWalletClient)
      val provider = aliceWalletClient.userStatus().party
      waitForSvToIngestFeaturedAppRight(
        sv1Backend,
        PartyId.tryFromProtoPrimitive(provider),
      )
      val rightCid = sv1ScanBackend
        .lookupFeaturedAppRight(PartyId.tryFromProtoPrimitive(provider))
        .value
        .contractId
      val existingVoteRequests = sv1Backend.listVoteRequests().map(_.contractId).toSet

      withFrontEnd("sv1") { implicit webDriver =>
        actAndCheck(
          "sv1 opens the unfeature form", {
            go to s"http://localhost:$sv1UIPort/governance/proposals/create?action=SRARC_RevokeFeaturedAppRight"
            loginOnCurrentPage(sv1UIPort, sv1Backend.config.ledgerApiUser)
          },
        )(
          "the form shows the provider field",
          _ => find(id("revoke-featured-app-partyId")) should not be empty,
        )

        actAndCheck(
          "sv1 picks the right's contract id and submits", {
            fillOutTextField("revoke-featured-app-partyId", provider)
            selectFirstMuiOption("revoke-featured-app-rightCid-dropdown")
            fillOutTextField("revoke-featured-app-summary", "Unfeature alice")
            fillOutTextField("revoke-featured-app-url", "https://example.com/")
            eventually() {
              webDriver.findElement(By.id("submit-button")).click()
            }
            eventually() {
              val submitButton = webDriver.findElement(By.id("submit-button"))
              submitButton.getText shouldBe "Submit Proposal"
            }
            eventually() {
              webDriver.findElement(By.id("submit-button")).click()
            }
          },
        )(
          "sv1 is back on the governance page",
          _ => find(id("initiate-proposal-button")) should not be empty,
        )
      }

      clue("the vote names the right's contract id") {
        eventually() {
          val createdRightCids = sv1Backend
            .listVoteRequests()
            .filterNot(request => existingVoteRequests.contains(request.contractId))
            .map(_.payload.action)
            .collect { case arc: ARC_DsoRules => arc.dsoAction }
            .collect { case revoke: SRARC_RevokeFeaturedAppRight =>
              revoke.dsoRules_RevokeFeaturedAppRightValue.rightCid
            }
          createdRightCids shouldBe Seq(rightCid)
        }
      }
    }
  }
}
