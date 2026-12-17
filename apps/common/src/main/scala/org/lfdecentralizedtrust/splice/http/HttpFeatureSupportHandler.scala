// Copyright © Splice contributors

package org.lfdecentralizedtrust.splice.http

import com.digitalasset.canton.data.CantonTimestamp
import com.digitalasset.canton.logging.NamedLogging
import com.digitalasset.canton.topology.PartyId
import com.digitalasset.canton.tracing.{Spanning, TraceContext}
import io.opentelemetry.api.trace.Tracer
import org.lfdecentralizedtrust.splice.environment.PackageVersionSupport
import org.lfdecentralizedtrust.splice.http.v0.definitions.FeatureSupportResponse
import org.lfdecentralizedtrust.splice.http.v0.definitions.FeatureSupportResponse.RevokeFeaturedAppRightInstruction

import scala.concurrent.{ExecutionContext, Future}
import scala.util.control.NonFatal

trait HttpFeatureSupportHandler extends Spanning with NamedLogging {

  protected val packageVersionSupport: PackageVersionSupport
  protected val workflowId: String
  protected implicit val tracer: Tracer

  def readFeatureSupport(
      dsoParty: PartyId
  )(implicit
      ec: ExecutionContext,
      tc: TraceContext,
      tracer: Tracer,
  ): Future[FeatureSupportResponse] = {
    withSpan(s"$workflowId.featureSupport") { implicit tc => _ =>
      packageVersionSupport
        .supportsFeaturedAppUnderlock(Seq(dsoParty), CantonTimestamp.now())
        .map { revokeFeaturedAppRightInstruction =>
          FeatureSupportResponse(
            revokeFeaturedAppRightInstruction =
              if (revokeFeaturedAppRightInstruction.supported)
                RevokeFeaturedAppRightInstruction.Supported
              else RevokeFeaturedAppRightInstruction.Unsupported
          )
        }
        .recover { case NonFatal(e) =>
          // Report the revoke right instruction flag as unknown: the SV UI
          // then keeps the vote type it already shows, or keeps loading,
          // instead of switching the vote type on a failed check.
          logger.info(
            "Could not determine the revoke right instruction flag",
            e,
          )
          FeatureSupportResponse(revokeFeaturedAppRightInstruction =
            RevokeFeaturedAppRightInstruction.Unknown
          )
        }
    }

  }
}
