// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.wallet.admin.http

import org.lfdecentralizedtrust.splice.http.v0.status.wallet.WalletResource as r0
import org.lfdecentralizedtrust.splice.http.v0.{status, definitions as d0}
import org.lfdecentralizedtrust.splice.scan.admin.api.client.BftScanConnection
import org.lfdecentralizedtrust.splice.wallet.UserWalletManager
import com.digitalasset.canton.caching.ScaffeineCache
import com.digitalasset.canton.config.NonNegativeFiniteDuration
import com.digitalasset.canton.logging.NamedLoggerFactory
import com.digitalasset.canton.topology.PartyId
import com.github.blemale.scaffeine.Scaffeine
import io.opentelemetry.api.trace.Tracer
import org.apache.pekko.stream.Materializer
import org.lfdecentralizedtrust.splice.auth.AuthenticationOnlyAuthExtractor.AuthenticatedRequest

import scala.concurrent.{ExecutionContext, Future}

/** Handler for endpoints that require user authentication,
  * but do not require the user to have a wallet installed.
  */
class HttpStatusWalletHandler(
    override protected val walletManager: UserWalletManager,
    scanConnection: BftScanConnection,
    featuredAppRightCacheTimeToLive: NonNegativeFiniteDuration,
    protected val loggerFactory: NamedLoggerFactory,
)(implicit
    ec: ExecutionContext,
    mat: Materializer,
    tracer: Tracer,
) extends status.wallet.WalletHandler[AuthenticatedRequest]
    with HttpWalletHandlerUtil {
  protected val workflowId = this.getClass.getSimpleName

  // Look up the right in scan, as the user is not necessarily a stakeholder of it.
  // Cached to avoid a scan request on every call of this endpoint.
  private val hasFeaturedAppRightCache =
    ScaffeineCache.buildTracedAsync[Future, PartyId, Boolean](
      Scaffeine()
        .expireAfterWrite(featuredAppRightCacheTimeToLive.asFiniteApproximation)
        // Bounds the cache by the number of wallet users of the validator; entries are small.
        .maximumSize(10000),
      implicit tc => party => scanConnection.lookupFeaturedAppRight(party).map(_.isDefined),
    )(logger, "hasFeaturedAppRight")

  override def userStatus(respond: r0.UserStatusResponse.type)()(
      tuser: AuthenticatedRequest
  ): Future[r0.UserStatusResponse] = {
    implicit val AuthenticatedRequest(user, traceContext) = tuser
    withSpan(s"$workflowId.userStatus") { implicit traceContext => _ =>
      for {
        optWallet <- walletManager.lookupUserWallet(user)
        hasFeaturedAppRight <- optWallet match {
          case None => Future(false)
          case Some(wallet) => hasFeaturedAppRightCache.get(wallet.store.key.endUserParty)
        }
        optInstall <- optWallet match {
          case None =>
            Future(None)
          case Some(w) => w.store.lookupInstall()
        }
      } yield {
        d0.UserStatusResponse(
          partyId = optWallet.fold("")(_.store.key.endUserParty.toProtoPrimitive),
          userOnboarded = optWallet.isDefined,
          userWalletInstalled = optInstall.isDefined,
          hasFeaturedAppRight = hasFeaturedAppRight,
        )
      }
    }
  }

  override def featureSupport(respond: r0.FeatureSupportResponse.type)()(
      tuser: AuthenticatedRequest
  ): Future[r0.FeatureSupportResponse] = {
    implicit val AuthenticatedRequest(_, traceContext) = tuser
    withSpan(s"$workflowId.featureSupport") { _ => _ =>
      // Both features are supported by the minimum supported Daml versions.
      Future.successful(
        r0.FeatureSupportResponse.OK(
          d0.WalletFeatureSupportResponse(
            tokenStandard = true,
            transferPreapprovalDescription = true,
          )
        )
      )
    }
  }

}
