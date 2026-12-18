package org.lfdecentralizedtrust.splice.util

import org.lfdecentralizedtrust.splice.integration.tests.SpliceTests.TestCommon
import org.lfdecentralizedtrust.splice.integration.tests.FrontendTestCommon
import org.openqa.selenium.By

trait SvFrontendTestUtil extends TestCommon {
  this: CommonAppInstanceReferences & FrontendTestCommon =>

  def setExpiryDate(party: String, formPrefix: String, dateTime: String)(implicit
      webDriver: WebDriverType
  ) = {
    eventuallySucceeds() {
      setDateTime(party, s"$formPrefix-expiry-date-field", dateTime)
    }
  }

  def setEffectiveDate(party: String, formPrefix: String, dateTime: String)(implicit
      webDriver: WebDriverType
  ) = {
    eventuallySucceeds() {
      setDateTime(party, s"$formPrefix-effective-date-field", dateTime)
    }
  }

  // TODO(canton-network/splice-sv-fa-locking#321): remove: only
  // SvFrontendLegacyUnfeatureIntegrationTest uses it.
  def selectFirstMuiOption(dropdownId: String)(implicit webDriver: WebDriverType): Unit = {
    // Reset potentially stale state and retry the full open+select sequence.
    eventually() {
      webDriver.findElement(By.tagName("body")).sendKeys(org.openqa.selenium.Keys.ESCAPE)

      val dropdown = webDriver.findElement(By.id(dropdownId))
      dropdown.getAttribute("aria-disabled") should not be "true"
      dropdown.click()

      val options = webDriver.findElements(By.cssSelector("li[role='option']"))
      options.size should be > 0
      options.get(0).click()
    }
  }

  // This helper is required for filling out form fields with long strings.
  // If those inputs are not chunked, the react throws out warnings with vague messages.
  def fillOutTextField(elementId: String, text: String, chunkSize: Int = 16)(implicit
      webDriver: WebDriverType
  ) = {
    eventually() {
      inside(find(id(elementId))) { case Some(element) =>
        text.grouped(chunkSize).foreach { chunk =>
          element.underlying.sendKeys(chunk)
        }
      }
    }
  }

}
