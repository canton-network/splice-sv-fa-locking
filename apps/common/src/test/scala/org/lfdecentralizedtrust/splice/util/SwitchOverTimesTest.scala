// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.util

import com.digitalasset.canton.BaseTest
import com.digitalasset.daml.lf.language.Ast
import org.lfdecentralizedtrust.splice.environment.DarResources
import org.scalatest.wordspec.AnyWordSpec

import java.time.Instant
import scala.util.Using

class SwitchOverTimesTest extends AnyWordSpec with BaseTest {

  private val t0 = Instant.parse("2027-01-01T00:00:00Z")
  private val t1 = Instant.parse("2027-01-02T00:00:00Z")
  private val known = SwitchOverTimes.UseCip104AmendedCalculationAfter.key

  "SwitchOverTimes.allKeys" should {
    "hold each key once per scope" in {
      val ids = SwitchOverTimes.allKeys.map(k => (k.scope, k.key))
      ids.distinct should have size ids.size.toLong
    }

    "keep the existing key strings" in {
      SwitchOverTimes.allKeys.map(_.key) should contain theSameElementsAs Seq(
        "no-featured-app-choice-context",
        "cip-104/use-amended-calculation-after",
        "cip-127/hide-featured-app-right-from-provider",
        "cip-127/enable-featured-app-underlock-enforcement",
      )
    }
  }

  "SwitchOverTimes.findKey" should {
    "find a known key only in its scope" in {
      SwitchOverTimes.findKey(SwitchOverScope.DsoRules, known) shouldBe Some(
        SwitchOverTimes.UseCip104AmendedCalculationAfter
      )
      SwitchOverTimes.findKey(SwitchOverScope.AmuletRules, known) shouldBe None
    }
  }

  "SwitchOverTimes.unknownChangedKeys" should {
    "return added and changed unknown keys, sorted" in {
      SwitchOverTimes.unknownChangedKeys(
        SwitchOverScope.DsoRules,
        current = Map("b" -> t0, "c" -> t0),
        proposed = Map("c" -> t1, "b" -> t0, "a" -> t0),
      ) shouldBe Seq("a" -> t0, "c" -> t1)
    }

    "ignore known, unchanged and removed keys" in {
      SwitchOverTimes.unknownChangedKeys(
        SwitchOverScope.DsoRules,
        current = Map("gone" -> t0, "same" -> t0),
        proposed = Map("same" -> t0, known -> t1),
      ) shouldBe empty
    }

    "treat a key known in another scope as unknown" in {
      SwitchOverTimes.unknownChangedKeys(
        SwitchOverScope.AmuletRules,
        current = Map.empty,
        proposed = Map(known -> t0),
      ) shouldBe Seq(known -> t0)
    }
  }

  "Daml switch-over keys" should {
    "all be known DsoRules keys" in {
      val path = DarResources.dsoGovernance.latest.path
      val stream = Option(getClass.getClassLoader.getResourceAsStream(path))
        .getOrElse(fail(s"DAR resource not found: $path"))
      val (_, pkg) = Using.resource(stream)(s => DarUtil.readDar(path, s).main)

      val damlKeys: Seq[(String, String)] = for {
        (moduleName, module) <- pkg.modules.toSeq
        (defName, definition) <- module.definitions.toSeq
          .filter(_._1.toString.endsWith("SwitchOverKey"))
        text <- (definition match {
          case Ast.DValue(_, body) => textLiteral(body)
          case _ => None
        }).toList
      } yield s"$moduleName:$defName" -> text

      // There were two keys defined in Daml at the time this test was added
      damlKeys.size should be >= 2
      damlKeys.foreach { case (name, key) =>
        withClue(s"$name = \"$key\"") {
          SwitchOverTimes.findKey(SwitchOverScope.DsoRules, key) should not be empty
        }
      }
    }
  }

  private def textLiteral(expr: Ast.Expr): Option[String] = expr match {
    case Ast.EBuiltinLit(Ast.BLText(text)) => Some(text)
    case Ast.ELocation(_, inner) => textLiteral(inner)
    case _ => None
  }
}
