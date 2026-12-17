// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.http

import com.digitalasset.canton.BaseTest
import com.digitalasset.canton.data.CantonTimestamp
import com.digitalasset.canton.logging.NamedLoggerFactory
import com.digitalasset.canton.topology.PartyId
import com.digitalasset.canton.tracing.{NoReportingTracerProvider, TraceContext}
import io.opentelemetry.api.trace.Tracer
import org.lfdecentralizedtrust.splice.environment.PackageVersionSupport
import org.lfdecentralizedtrust.splice.environment.PackageVersionSupport.FeatureSupport
import org.lfdecentralizedtrust.splice.http.v0.definitions.FeatureSupportResponse.RevokeFeaturedAppRightInstruction
import org.scalatest.wordspec.AsyncWordSpec

import scala.concurrent.Future

class HttpFeatureSupportHandlerTest extends AsyncWordSpec with BaseTest {

  private val dsoParty = PartyId.tryFromProtoPrimitive("dso::1220dso")

  private def handler(
      featuredAppUnderlockSupport: Future[FeatureSupport]
  ): HttpFeatureSupportHandler = {
    val support = mock[PackageVersionSupport]
    when(
      support.supportsFeaturedAppUnderlock(
        any[Seq[PartyId]],
        any[CantonTimestamp],
      )(any[TraceContext])
    ).thenReturn(featuredAppUnderlockSupport)
    val testLoggerFactory = loggerFactory
    new HttpFeatureSupportHandler {
      override protected val packageVersionSupport: PackageVersionSupport = support
      override protected val workflowId: String = "test"
      override protected implicit val tracer: Tracer = NoReportingTracerProvider.tracer
      override protected def loggerFactory: NamedLoggerFactory = testLoggerFactory
    }
  }

  "readFeatureSupport" should {
    "report the revoke instruction as supported once the DSO party vets it" in {
      handler(Future.successful(FeatureSupport(supported = true, Seq.empty)))
        .readFeatureSupport(dsoParty)(
          executionContext,
          traceContext,
          NoReportingTracerProvider.tracer,
        )
        .map(
          _.revokeFeaturedAppRightInstruction shouldBe RevokeFeaturedAppRightInstruction.Supported
        )
    }

    "report the revoke instruction as unsupported before it is vetted" in {
      handler(Future.successful(FeatureSupport(supported = false, Seq.empty)))
        .readFeatureSupport(dsoParty)(
          executionContext,
          traceContext,
          NoReportingTracerProvider.tracer,
        )
        .map(
          _.revokeFeaturedAppRightInstruction shouldBe RevokeFeaturedAppRightInstruction.Unsupported
        )
    }

    "report the revoke instruction as unknown when the lookup fails" in {
      handler(Future.failed(new RuntimeException("participant unavailable")))
        .readFeatureSupport(dsoParty)(
          executionContext,
          traceContext,
          NoReportingTracerProvider.tracer,
        )
        .map(_.revokeFeaturedAppRightInstruction shouldBe RevokeFeaturedAppRightInstruction.Unknown)
    }
  }
}
