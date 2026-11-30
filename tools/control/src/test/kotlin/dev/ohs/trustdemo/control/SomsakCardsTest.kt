/*
 * Copyright 2026 Open Health Stack Foundation
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package dev.ohs.trustdemo.control

import dev.ohs.trustdemo.trustkit.CardSigner
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import who.smart.trust.HcertResult
import who.smart.trust.core.DEFAULT_LIMITS
import who.smart.trust.core.Hcert
import who.smart.trust.payloads.Payload

private const val PREQUAL = "http://smart.who.int/pcmt-vaxprequal/CodeSystem/PreQualProductIds"

class SomsakCardsTest {
  private val medplum = FakeMedplum()

  private fun stored(type: String) =
    medplum.stored.values.filter { it["resourceType"]?.jsonPrimitive?.content == type }

  private fun JsonObject.text(name: String) = getValue(name).jsonPrimitive.content

  @Test
  fun theResetPrintsACardForEachOfSomsaksBirthDoses() = runTest {
    medplum.admin.seedBase(ig)
    medplum.admin.seedJ1(ig, days = 322)

    val hospitalNumber =
      stored("Patient").single().identifiers().single { it.startsWith("$HOSPITAL_NUMBER_SYSTEM|") }
    val doses =
      stored("Immunization").associate {
        it.text("id") to
          it
            .getValue("vaccineCode")
            .jsonObject
            .getValue("coding")
            .jsonArray
            .map { coding -> coding.jsonObject }
            .single { coding -> coding.text("system") == PREQUAL }
            .text("code")
      }
    val cards =
      stored("DocumentReference").associate { card ->
        val attachment =
          card.getValue("content").jsonArray.single().jsonObject.getValue("attachment").jsonObject
        assertEquals("current", card.text("status"))
        assertEquals(true, hospitalNumber in card.identifiers())
        attachment.text("title").removeSuffix(".hc1") to
          CardSigner.product(String(Base64.getDecoder().decode(attachment.text("data"))))
      }

    assertEquals(2, doses.size)
    assertEquals(doses, cards)
  }

  @Test
  fun aGroupsSomsakIsFiledUnderItsHospital() = runTest {
    val group = CodelabGroup(4)
    medplum.admin.seedBase(ig)
    medplum.admin.seedBase(ig, group)
    medplum.admin.seedJ1(ig, days = 322, group = group)

    val hospital =
      medplum.stored.entries.single { it.value.igId() == "TrustDemoKesaroHospital-g4" }.key
    val patient = stored("Patient").single()
    val name = patient.getValue("name").jsonArray.first().jsonObject
    assertEquals(
      listOf("Somsak4"),
      name.getValue("given").jsonArray.map { it.jsonPrimitive.content },
    )
    assertEquals(
      "$HOSPITAL_NUMBER_SYSTEM|CRH-HN-G4-104377",
      patient.identifiers().first { it.startsWith("$HOSPITAL_NUMBER_SYSTEM|") },
    )
    val filed =
      (stored("Patient") + stored("Immunization") + stored("DocumentReference")).map {
        it.accounts()
      }
    assertEquals(List(filed.size) { listOf(hospital) }, filed)
    assertEquals(
      List(filed.size) { listOf("4") },
      (stored("Patient") + stored("Immunization") + stored("DocumentReference")).map {
        it.groupTags()
      },
    )
    val holders =
      stored("DocumentReference").map { card ->
        val data =
          card
            .getValue("content")
            .jsonArray
            .single()
            .jsonObject
            .getValue("attachment")
            .jsonObject
            .text("data")
        val hc1 = String(Base64.getDecoder().decode(data))
        val read = Hcert.verifier.readUnverified(hc1, Hcert.subclaims.newRegistry(), DEFAULT_LIMITS)
        (read as HcertResult.Ok)
          .value
          .entries
          .firstNotNullOf { it.payload as? Payload.DvcMin }
          .value
          .n
      }
    assertEquals(listOf("Somsak4 SENGMANY", "Somsak4 SENGMANY"), holders)
  }

  private fun JsonObject.accounts() =
    getValue("meta").jsonObject["accounts"]?.jsonArray.orEmpty().map {
      it.jsonObject.getValue("reference").jsonPrimitive.content
    }

  private fun JsonObject.groupTags() =
    getValue("meta")
      .jsonObject["tag"]
      ?.jsonArray
      .orEmpty()
      .filter { it.jsonObject["system"]?.jsonPrimitive?.content == GROUP_SYSTEM }
      .map { it.jsonObject.getValue("code").jsonPrimitive.content }
}
