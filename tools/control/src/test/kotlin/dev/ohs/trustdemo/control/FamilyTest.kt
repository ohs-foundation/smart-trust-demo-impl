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
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

private const val SHARED = "shared-demo-pw"

class FamilyTest {
  private val hapi =
    FakeStoryHapi(
      listOf(
        parent("Mother", "Nina", "Kimani", "RpMother"),
        parent("Father", "Juma", "Kimani", "RpFather"),
        relatedPerson("RpMother", "Kid"),
        relatedPerson("RpFather", "Kid"),
        buildJsonObject {
          put("resourceType", "Patient")
          put("id", "Unlinked")
        },
        buildJsonObject {
          put("resourceType", "Group")
          put("id", "House")
          put("type", "person")
          put("actual", true)
          put("managingEntity", buildJsonObject { put("reference", "RelatedPerson/RpMother") })
          put(
            "member",
            buildJsonArray {
              listOf("Mother", "Father", "Kid").forEach {
                add(
                  buildJsonObject {
                    put("entity", buildJsonObject { put("reference", "Patient/$it") })
                  }
                )
              }
            },
          )
        },
      )
    )

  @Test
  fun aLinkedFamilyLoginSignsInWithTheSharedPassword() = runTest {
    val keycloak = FakeKeycloak()
    val login = Families(hapi.server, keycloak.admin, SHARED).add("Mother", "nina")

    assertEquals(FamilyLogin("nina", "Patient/Mother", "Group/House"), login)
    val user = keycloak.users.single()
    assertEquals(
      "Patient/Mother",
      user
        .getValue("attributes")
        .jsonObject
        .getValue("fhirUser")
        .jsonArray
        .single()
        .jsonPrimitive
        .content,
    )
    assertEquals(
      listOf("/Trust demo family"),
      user.getValue("groups").jsonArray.map { it.jsonPrimitive.content },
    )
    assertEquals(null, user["requiredActions"])
    val password = user.getValue("credentials").jsonArray.single().jsonObject
    assertEquals("password", password.text("type"))
    assertEquals(SHARED, password.text("value"))
    assertEquals("false", password.text("temporary"))
    assertEquals("Nina Kimani", "${user.text("firstName")} ${user.text("lastName")}")
    assertEquals("true", user.text("enabled"))
    assertContains(keycloak.forms.single(), "grant_type=client_credentials")
    assertContains(keycloak.forms.single(), "client_id=trust-demo-cli")
  }

  @Test
  fun aPatientNotOnOnesaIsRefusedAndNothingIsWritten() = runTest {
    val keycloak = FakeKeycloak()
    val refusal =
      assertFailsWith<CliktError> {
        Families(hapi.server, keycloak.admin, SHARED).add("Nobody", "nina")
      }
    assertContains(refusal.message.orEmpty(), "Patient/Nobody is not on Onesa")
    assertTrue(keycloak.users.isEmpty())
  }

  @Test
  fun aUsernameThatExistsIsRefused() = runTest {
    val keycloak = FakeKeycloak(listOf(buildJsonObject { put("username", "nina") }))
    val refusal =
      assertFailsWith<CliktError> {
        Families(hapi.server, keycloak.admin, SHARED).add("Mother", "nina")
      }
    assertContains(refusal.message.orEmpty(), "already has a user named nina")
    assertEquals(1, keycloak.users.size)
  }

  @Test
  fun aParentWhoAlreadySignsInIsRefused() = runTest {
    val keycloak = FakeKeycloak()
    Families(hapi.server, keycloak.admin, SHARED).add("Mother", "nina")
    val refusal =
      assertFailsWith<CliktError> {
        Families(hapi.server, keycloak.admin, SHARED).add("Mother", "nina2")
      }
    assertContains(refusal.message.orEmpty(), "already signs in as nina")
  }

  @Test
  fun aParentWithNoRelatedPersonLinkIsToldToRegisterTheNewbornFirst() = runTest {
    val refusal =
      assertFailsWith<CliktError> {
        Families(hapi.server, FakeKeycloak().admin, SHARED).add("Unlinked", "x")
      }
    assertContains(refusal.message.orEmpty(), "register a newborn in J2")
  }

  @Test
  fun theParentWhoDoesNotManageTheHouseholdSignsInToItThroughTheirChild() = runTest {
    val keycloak = FakeKeycloak()

    val login = Families(hapi.server, keycloak.admin, SHARED).add("Father", "juma")

    assertEquals(FamilyLogin("juma", "Patient/Father", "Group/House"), login)
    assertEquals(listOf("juma"), keycloak.usernames)
  }

  @Test
  fun aFamilyLoginAddedInAGroupCarriesIt() = runTest {
    val keycloak = FakeKeycloak()
    val families = Families(hapi.server, keycloak.admin, SHARED)

    families.add("Mother", "nina", CodelabGroup(3))
    families.add("Father", "juma")

    assertEquals(mapOf(3 to listOf("nina")), keycloak.admin.codelabGroups())
    assertEquals(
      listOf("Patient/Mother", "Patient/Father"),
      keycloak.users.map {
        it
          .getValue("attributes")
          .jsonObject
          .getValue("fhirUser")
          .jsonArray
          .single()
          .jsonPrimitive
          .content
      },
    )
  }

  private fun relatedPerson(id: String, child: String) = buildJsonObject {
    put("resourceType", "RelatedPerson")
    put("id", id)
    put("patient", buildJsonObject { put("reference", "Patient/$child") })
  }

  private fun parent(id: String, given: String, family: String, related: String) = buildJsonObject {
    put("resourceType", "Patient")
    put("id", id)
    put(
      "name",
      buildJsonArray {
        add(
          buildJsonObject {
            put("family", family)
            put("given", buildJsonArray { add(JsonPrimitive(given)) })
          }
        )
      },
    )
    put(
      "link",
      buildJsonArray {
        add(
          buildJsonObject {
            put("other", buildJsonObject { put("reference", "RelatedPerson/$related") })
            put("type", "seealso")
          }
        )
      },
    )
  }
}
