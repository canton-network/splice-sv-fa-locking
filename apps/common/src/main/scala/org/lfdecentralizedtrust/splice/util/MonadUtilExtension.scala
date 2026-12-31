// Copyright © Splice contributors

package org.lfdecentralizedtrust.splice.util

import cats.Monad

object MonadUtilExtension {
  final implicit class FBoolSyntax[F[_]](private val fBool: F[Boolean]) extends AnyVal {

    /** Behaves like `&&` but inside the `F` context.
      * Wont evaluate `other` unless `fBool` evaluates to `true`.
      */
    final def andM(other: => F[Boolean])(implicit F: Monad[F]): F[Boolean] =
      F.flatMap(fBool)(b => if (b) other else F.pure(b))

    /** Behaves like `||` but inside the `F` context.
      * Wont evaluate `other` unless `fBool` evaluates to `false`.
      */
    final def orM(other: => F[Boolean])(implicit F: Monad[F]): F[Boolean] =
      F.flatMap(fBool)(b => if (b) F.pure(b) else other)
  }
}
