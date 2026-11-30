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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

internal const val FAMILY_GROUP = "/Trust demo family"
internal const val EMAIL_DOMAIN = "trust-demo.example"

/** A family login just created; it signs in with the demo's shared password. */
data class FamilyLogin(val username: String, val patient: String, val household: String)

/**
 * Gives a parent registered on Onesa a family-wallet login with the demo's shared [password]. The
 * wallet finds the household through the token's `fhirUser`: the parent's Patient links to a
 * RelatedPerson, and the household is the Group that RelatedPerson manages, or that has the
 * RelatedPerson's child as a member. Both parents view it; only the manager, the informant of the
 * newborn's registration, shares it. A parent with no such household is refused before anything is
 * written.
 */
class Families(
  private val onesa: FhirServer,
  private val keycloak: KeycloakAdmin,
  private val password: String,
  private val groups: CodelabGroups? = null,
) {
  /**
   * A login added for a [group]'s participants carries the group, so its reset deletes it; a group
   * that is not set up, or a parent its facility does not manage, is refused.
   */
  suspend fun add(patientId: String, username: String, group: CodelabGroup? = null): FamilyLogin {
    group?.let {
      checkNotNull(groups) { "a group's login needs the codelab groups" }.requireSetUp(it)
    }
    val patient =
      onesa.search("Patient", mapOf("_id" to patientId)).firstOrNull()
        ?: throw CliktError("Patient/$patientId is not on Onesa — register the household first")
    group?.let {
      val facility = Scope.of(it).facility
      val managing = patient.fields()["managingOrganization"]?.jsonObject?.text("reference")
      if (managing != facility) {
        throw CliktError(
          "Patient/$patientId is managed by $managing, not group ${it.number}'s $facility"
        )
      }
    }
    val household = household(patientId, patient.fields())
    if (keycloak.usernameTaken(username)) {
      throw CliktError("Keycloak already has a user named $username")
    }
    keycloak.loginsFor("Patient/$patientId").firstOrNull()?.let {
      throw CliktError("Patient/$patientId already signs in as $it")
    }
    keycloak.create(user(username, patientId, patient.fields(), group))
    return FamilyLogin(username, "Patient/$patientId", household)
  }

  private suspend fun household(patientId: String, patient: JsonObject): String {
    val related =
      patient["link"]?.jsonArray.orEmpty().mapNotNull {
        it.jsonObject["other"]?.jsonObject?.text("reference")
      }
    if (related.none { it.startsWith("RelatedPerson/") }) {
      throw CliktError(
        "Patient/$patientId has no link to a RelatedPerson, so the wallet cannot find a household: " +
          "register a newborn in J2 (Register Household) with this parent first"
      )
    }
    onesa
      .search("Group", mapOf("managing-entity" to related.joinToString(",")))
      .firstOrNull()
      ?.let {
        return "Group/${it.id}"
      }
    val children =
      related
        .filter { it.startsWith("RelatedPerson/") }
        .flatMap {
          onesa.search("RelatedPerson", mapOf("_id" to it.removePrefix("RelatedPerson/")))
        }
        .mapNotNull { it.fields()["patient"]?.jsonObject?.text("reference") }
    children
      .firstNotNullOfOrNull { onesa.search("Group", mapOf("member" to it)).firstOrNull() }
      ?.let {
        return "Group/${it.id}"
      }
    throw CliktError(
      "No household holds a child of Patient/$patientId: register the newborn in J2 " +
        "(Register Household) naming this parent first"
    )
  }

  private fun user(username: String, patientId: String, patient: JsonObject, group: CodelabGroup?) =
    buildJsonObject {
      val name = patient["name"]?.jsonArray?.firstOrNull()?.jsonObject
      put("username", username)
      put("enabled", true)
      put("emailVerified", true)
      put(
        "firstName",
        name?.get("given")?.jsonArray?.firstOrNull()?.let { (it as JsonPrimitive).content }
          ?: username,
      )
      put("lastName", name?.text("family") ?: "(TEST ONLY)")
      put("email", "$username@$EMAIL_DOMAIN")
      put(
        "attributes",
        buildJsonObject {
          put("fhirUser", JsonArray(listOf(JsonPrimitive("Patient/$patientId"))))
          group?.let { put("codelabGroup", JsonArray(listOf(JsonPrimitive("${it.number}")))) }
        },
      )
      put("groups", buildJsonArray { add(JsonPrimitive(FAMILY_GROUP)) })
      put(
        "credentials",
        buildJsonArray {
          add(
            buildJsonObject {
              put("type", "password")
              put("value", password)
              put("temporary", false)
            }
          )
        },
      )
    }
}
