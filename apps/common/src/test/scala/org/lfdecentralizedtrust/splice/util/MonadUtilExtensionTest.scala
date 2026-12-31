package org.lfdecentralizedtrust.splice.util

import com.digitalasset.canton.BaseTest
import org.lfdecentralizedtrust.splice.util.MonadUtilExtension.*
import org.scalatest.wordspec.AnyWordSpec

class MonadUtilExtensionTest extends AnyWordSpec with BaseTest {
  "orM" should {
    "use boolean or logic" in {
      Option(true).orM(Option(true)) shouldBe Option(true)
      Option(true).orM(Option(false)) shouldBe Option(true)
      Option(false).orM(Option(true)) shouldBe Option(true)
      Option(false).orM(Option(false)) shouldBe Option(false)
    }

    "respect the monad's sequencing" in {
      Seq(true -> Some(true), false -> None).foreach { case (bool, expected) =>
        Option(bool).orM(None) shouldBe expected
        Option.empty[Boolean].orM(Option(bool)) shouldBe None
      }
    }

    "skip the second computation when the first returns true" in {
      Option(true).orM(throw new RuntimeException("boom")) shouldBe Option(true)
    }
  }
}
