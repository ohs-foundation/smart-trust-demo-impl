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

import com.github.ajalt.clikt.core.CliktError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

private const val SHARED = "shared-demo-pw"
private const val KEYCLOAK_USER_ID = "http://ohs.dev/identifiers/keycloak-user-id"

class GroupLoginsTest {
  private val group = CodelabGroup(2)
  private val hapi =
    FakeStoryHapi(
      listOf(
        practitioner("TrustDemoVilay-g2", staleLogin = true),
        practitioner("TrustDemoChanthason-g2"),
      )
    )
  private val keycloak = FakeKeycloak()
  private val logins = GroupLogins(hapi.server, keycloak.admin, SHARED)

  @Test
  fun aGroupGetsItsFourLoginsTagged() = runTest {
    logins.ensure(group)

    assertEquals(listOf("vilay2", "chanthason2", "bounmy2", "khamla2"), keycloak.usernames)
    val expected =
      mapOf(
        "vilay2" to Triple("Vilay2", "Practitioner/TrustDemoVilay-g2", "/Trust demo CHW"),
        "chanthason2" to
          Triple("Chanthason2", "Practitioner/TrustDemoChanthason-g2", "/Trust demo clinician"),
        "bounmy2" to Triple("Bounmy2", "Patient/TrustDemoBounmyPatient-g2", "/Trust demo family"),
        "khamla2" to Triple("Khamla2", "Patient/TrustDemoKhamlaPatient-g2", "/Trust demo family"),
      )
    keycloak.users.forEach { user ->
      val (given, fhirUser, realmGroup) = expected.getValue(user.text("username")!!)
      assertEquals(given, user.text("firstName"))
      assertEquals("(TEST ONLY)", user.text("lastName"))
      assertEquals("${user.text("username")}@trust-demo.example", user.text("email"))
      assertEquals("true", user.text("enabled"))
      assertEquals("true", user.text("emailVerified"))
      assertEquals(listOf("2"), user.attributeValues("codelabGroup"))
      assertEquals(listOf(fhirUser), user.attributeValues("fhirUser"))
      assertEquals(listOf(realmGroup), user.getValue("groups").jsonArray.map { it.content() })
      assertEquals(null, user["requiredActions"])
      val password = user.getValue("credentials").jsonArray.single().jsonObject
      assertEquals(SHARED, password.text("value"))
      assertEquals("false", password.text("temporary"))
    }
  }

  @Test
  fun thePractitionersCarryTheirLoginsIds() = runTest {
    logins.ensure(group)

    assertEquals(keycloak.idOf("vilay2"), keycloakIds("Practitioner/TrustDemoVilay-g2").single())
    assertEquals(
      keycloak.idOf("chanthason2"),
      keycloakIds("Practitioner/TrustDemoChanthason-g2").single(),
    )
    assertEquals(
      "kept",
      hapi.stored
        .getValue("Practitioner/TrustDemoVilay-g2")
        .getValue("identifier")
        .jsonArray
        .map { it.jsonObject }
        .single { it.text("system") == "urn:other" }
        .text("value"),
    )
  }

  @Test
  fun ensuringTwiceCreatesNothingNew() = runTest {
    logins.ensure(group)
    val ids = keycloak.users.map { it.text("id") }

    logins.ensure(group)

    assertEquals(ids, keycloak.users.map { it.text("id") })
    assertEquals(keycloak.idOf("vilay2"), keycloakIds("Practitioner/TrustDemoVilay-g2").single())
  }

  @Test
  fun aLoginNameTakenOutsideTheGroupIsRefused() = runTest {
    listOf(null, "3").forEach { tag ->
      val taken = FakeKeycloak()
      taken.admin.create(
        buildJsonObject {
          put("username", "bounmy2")
          tag?.let {
            put(
              "attributes",
              buildJsonObject { put("codelabGroup", JsonArray(listOf(JsonPrimitive(it)))) },
            )
          }
        }
      )

      val refusal =
        assertFailsWith<CliktError> { GroupLogins(hapi.server, taken.admin, SHARED).ensure(group) }

      assertEquals(
        "Keycloak already has a user named bounmy2 that is not group 2's",
        refusal.message,
      )
      assertEquals(listOf("bounmy2"), taken.usernames, "tagged $tag")
    }
  }

  @Test
  fun removingAddedLoginsKeepsTheSeededOnes() = runTest {
    logins.ensure(group)
    ensureOther("extra2", "2")
    ensureOther("other3", "3")

    logins.removeAdded(group)

    assertEquals(
      listOf("vilay2", "chanthason2", "bounmy2", "khamla2", "other3"),
      keycloak.usernames,
    )
    assertEquals(
      mapOf(2 to listOf("vilay2", "chanthason2", "bounmy2", "khamla2"), 3 to listOf("other3")),
      keycloak.admin.codelabGroups(),
    )
  }

  private suspend fun ensureOther(username: String, number: String) {
    keycloak.admin.create(
      buildJsonObject {
        put("username", username)
        put(
          "attributes",
          buildJsonObject { put("codelabGroup", JsonArray(listOf(JsonPrimitive(number)))) },
        )
      }
    )
  }

  private fun keycloakIds(reference: String) =
    hapi.stored
      .getValue(reference)
      .getValue("identifier")
      .jsonArray
      .map { it.jsonObject }
      .filter { it.text("system") == KEYCLOAK_USER_ID }
      .map { it.text("value") }

  private fun FakeKeycloak.idOf(username: String) =
    users.single { it.text("username") == username }.text("id")

  private fun JsonObject.attributeValues(name: String) =
    getValue("attributes").jsonObject.getValue(name).jsonArray.map { it.content() }

  private fun JsonElement.content() = jsonPrimitive.content

  private fun practitioner(id: String, staleLogin: Boolean = false) = buildJsonObject {
    put("resourceType", "Practitioner")
    put("id", id)
    put(
      "identifier",
      buildJsonArray {
        add(
          buildJsonObject {
            put("system", "urn:other")
            put("value", "kept")
          }
        )
        if (staleLogin) {
          add(
            buildJsonObject {
              put("system", KEYCLOAK_USER_ID)
              put("value", "stale")
            }
          )
        }
      },
    )
  }
}
