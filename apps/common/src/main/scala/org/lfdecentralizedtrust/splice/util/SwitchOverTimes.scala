// Copyright © Splice contributors

package org.lfdecentralizedtrust.splice.util

import com.digitalasset.canton.config.NonNegativeFiniteDuration
import com.digitalasset.canton.data.CantonTimestamp
import com.digitalasset.canton.time.Clock
import java.time.Instant
import org.lfdecentralizedtrust.splice.codegen.java.splice.dsorules.{DsoRules, DsoRulesConfig}

/** The config map that holds a switch-over key. */
sealed trait SwitchOverScope extends Product with Serializable

object SwitchOverScope {

  /** `svOperationsSwitchOverTimes` in the `DsoRules` config. */
  case object DsoRules extends SwitchOverScope

  /** `amuletSwitchOverTimes` in the `AmuletRules` config. */
  case object AmuletRules extends SwitchOverScope
}

/** A switch-over key in one of the config maps. */
sealed trait SwitchOverKey extends Product with Serializable {

  /** The key in the switch-over map. */
  val key: String

  /** The config map that holds the key. */
  val scope: SwitchOverScope

  /** One line about what the switch-over changes, shown in the SV UI. */
  val description: String

  /** How to pick the switch-over time, shown in the SV UI. */
  val guidance: String

  /** Default switch-over time, relative to the proposal's effective date. */
  val defaultOffset: NonNegativeFiniteDuration

  /** Earliest accepted switch-over time, relative to the effective date.
    * `None` means any time, including past times.
    */
  val minOffset: Option[NonNegativeFiniteDuration]
}

object SwitchOverTimes {
  private val oneDay: NonNegativeFiniteDuration = NonNegativeFiniteDuration.ofDays(1)

  /** Scan omits the featured app right from token standard choice contexts after this time. */
  case object NoFeaturedAppChoiceContext extends SwitchOverKey {
    val key = "no-featured-app-choice-context"
    val scope = SwitchOverScope.DsoRules
    val description =
      "Scan omits the featured app right from token standard choice contexts after this time."
    val guidance =
      "Set to the time from which apps no longer need the featured app right in the choice context."
    val defaultOffset = oneDay
    val minOffset = Some(oneDay)
  }

  /** Rounds opening at or after this time use the CIP-104 amended (TBAR v1.1)
    * activity-record computation.
    */
  case object UseCip104AmendedCalculationAfter extends SwitchOverKey {
    val key = "cip-104/use-amended-calculation-after"
    val scope = SwitchOverScope.DsoRules
    val description =
      "Rounds that open at or after this time use the CIP-104 amended (TBAR v1.1) activity-record computation."
    val guidance =
      "Set to a future time. A past time changes reward results that scan already computed."
    val defaultOffset = oneDay
    val minOffset = Some(oneDay)
  }

  /** Featured app rights granted or synced at or after this time are hidden from their provider.
    * Must match `hideFeaturedAppRightFromProviderSwitchOverKey` in `DsoRules.daml`.
    *
    * TODO(canton-network/splice-sv-fa-locking#297): make this a default
    */
  case object HideFeaturedAppRightFromProvider extends SwitchOverKey {
    val key = "cip-127/hide-featured-app-right-from-provider"
    val scope = SwitchOverScope.DsoRules
    val description =
      "Featured app rights granted or synced at or after this time are hidden from their provider."
    val guidance =
      "Set after all validators run a version that supports hidden featured app rights."
    val defaultOffset = oneDay
    val minOffset = Some(oneDay)
  }

  /** Gates new suspensions of underlocked featured app rights and the archival of suspended rights
    * whose grace period has passed. Lifting a suspension is not gated: a suspension stays until the
    * provider locks enough, whatever this switch-over says. If the switch-over moves into the future,
    * new suspensions and archives stop until it passes again.
    *
    * SV automation checks it as of `now - clockSkewAutomationDelay`, so that the check in Daml on the
    * ledger time also passes.
    * Must match `enableFeaturedAppUnderlockEnforcementSwitchOverKey` in `DsoRules.daml`.
    *
    * TODO(canton-network/splice-sv-fa-locking#297): make this a default
    */
  case object EnableFeaturedAppUnderlockEnforcement extends SwitchOverKey {
    val key = "cip-127/enable-featured-app-underlock-enforcement"
    val scope = SwitchOverScope.DsoRules
    val description =
      "Gates new suspensions of underlocked featured app rights and the archival of suspended rights whose grace period passed. Lifting a suspension is not gated."
    val guidance =
      "Set after providers had time to lock enough. Moving it into the future stops new suspensions and archives until it passes again."
    val defaultOffset = oneDay
    val minOffset = Some(oneDay)
  }

  /** All known keys, add every new one here. */
  val allKeys: Seq[SwitchOverKey] = Seq(
    NoFeaturedAppChoiceContext,
    UseCip104AmendedCalculationAfter,
    HideFeaturedAppRightFromProvider,
    EnableFeaturedAppUnderlockEnforcement,
  )

  /** All known keys, grouped into a map for constant-time lookup. */
  private val allKeysMap: Map[(SwitchOverScope, String), SwitchOverKey] =
    allKeys.groupMapReduce(key => (key.scope, key.key))(identity)((_, key) => key)

  def findKey(scope: SwitchOverScope, key: String): Option[SwitchOverKey] =
    allKeysMap.get((scope, key))

  /** The keys that `proposed` adds or changes compared to `current` and that are not known for
    * `scope`, sorted by key. Removed keys are ignored.
    */
  def unknownChangedKeys(
      scope: SwitchOverScope,
      current: Map[String, Instant],
      proposed: Map[String, Instant],
  ): Seq[(String, Instant)] =
    proposed.toSeq
      .filter { case (key, time) =>
        !current.get(key).contains(time) && findKey(scope, key).isEmpty
      }
      .sortBy(_._1)

  /** The default switch-over times used when founding a new DSO. */
  val defaultSvOperationsSwitchOverTimes: Map[String, CantonTimestamp] = Map(
    NoFeaturedAppChoiceContext.key -> CantonTimestamp.MinValue,
    UseCip104AmendedCalculationAfter.key -> CantonTimestamp.MinValue,
  )

  private def hasSwitchedOverAsOf(
      asOf: CantonTimestamp,
      times: java.util.Optional[java.util.Map[String, Instant]],
      key: SwitchOverKey,
  ): Boolean = {
    val timeO = Option(times.orElse(java.util.Map.of()).get(key.key))
    timeO.fold(false)(time => asOf >= CantonTimestamp.assertFromInstant(time))
  }

  /** Whether the switch-over for `key` configured in `config` happened at or before `asOf`. */
  def hasSwitchedOverAsOf(
      asOf: CantonTimestamp,
      config: DsoRulesConfig,
      key: SwitchOverKey,
  ): Boolean =
    hasSwitchedOverAsOf(asOf, config.svOperationsSwitchOverTimes, key)

  /** Whether the switch-over for `key` configured in `dsoRules` happened at or before `asOf`. */
  def hasSwitchedOverAsOf(asOf: CantonTimestamp, dsoRules: DsoRules, key: SwitchOverKey): Boolean =
    hasSwitchedOverAsOf(asOf, dsoRules.config, key)

  private def shouldSwitchOver(clock: Clock, dsoRules: DsoRules, key: SwitchOverKey): Boolean =
    hasSwitchedOverAsOf(clock.now, dsoRules, key)

  def omitFeaturedAppRightInChoiceContext(clock: Clock, dsoRules: DsoRules) =
    shouldSwitchOver(clock, dsoRules, NoFeaturedAppChoiceContext)

  def hideFeaturedAppRightFromProvider(clock: Clock, dsoRules: DsoRules): Boolean =
    shouldSwitchOver(clock, dsoRules, HideFeaturedAppRightFromProvider)
}
