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
import dev.ohs.fhir.model.r4.Identifier
import dev.ohs.fhir.model.r4.Practitioner
import dev.ohs.fhir.model.r4.String as FhirString
import dev.ohs.fhir.model.r4.Uri
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val KEYCLOAK_USER_ID = "http://ohs.dev/identifiers/keycloak-user-id"
private const val CHW_GROUP = "/Trust demo CHW"
private const val CLINICIAN_GROUP = "/Trust demo clinician"
private const val LAST_NAME = "(TEST ONLY)"

/**
 * Creates and links a codelab group's four Keycloak logins, each with the demo's shared [password].
 * The gateway finds a staff login's Practitioner by the Keycloak user id on the Practitioner, so
 * [link] writes it there; parents are found through their login's `fhirUser`.
 */
class GroupLogins(
  private val onesa: FhirServer,
  private val keycloak: KeycloakAdmin,
  private val password: String,
) {
  /**
   * Creates the group's missing logins, then links its Practitioners to them. A login name held by
   * a user not tagged with the group is refused before any login is written.
   */
  suspend fun ensure(group: CodelabGroup) {
    val own = keycloak.codelabGroups()[group.number].orEmpty()
    val missing = group.logins.filterValues { it !in own }
    missing.values
      .firstOrNull { keycloak.usernameTaken(it) }
      ?.let {
        throw CliktError(
          "Keycloak already has a user named $it that is not group ${group.number}'s"
        )
      }
    missing.forEach { (persona, username) -> keycloak.create(user(group, persona, username)) }
    link(group)
  }

  /** Sets each group Practitioner's Keycloak user id to its login's, replacing an older one. */
  suspend fun link(group: CodelabGroup) {
    listOf(Persona.CHW to VILAY, Persona.CLINICIAN to CHANTHASON).forEach { (persona, base) ->
      val userId =
        keycloak.userId(group.logins.getValue(persona))
          ?: throw CliktError("${group.logins.getValue(persona)} has no Keycloak login yet")
      val id = group.id(base)
      val practitioner =
        onesa
          .search("Practitioner", mapOf("_id" to id))
          .filterIsInstance<Practitioner>()
          .firstOrNull()
          ?: throw CliktError("Practitioner/$id is not on Onesa — seed the group first")
      val others = practitioner.identifier.filter { it.system?.value != KEYCLOAK_USER_ID }
      val linked =
        Identifier(system = Uri(value = KEYCLOAK_USER_ID), value = FhirString(value = userId))
      if (practitioner.identifier != others + linked) {
        onesa.update(practitioner.copy(identifier = others + linked))
      }
    }
  }

  /** Deletes the group's logins other than its four seeded ones. */
  suspend fun removeAdded(group: CodelabGroup) {
    val seeded = group.logins.values.toSet()
    keycloak
      .codelabGroups()[group.number]
      .orEmpty()
      .filterNot { it in seeded }
      .forEach { keycloak.delete(it) }
  }

  private fun user(group: CodelabGroup, persona: Persona, username: String) = buildJsonObject {
    val (given, fhirUser, realmGroup) =
      when (persona) {
        Persona.CHW -> Triple("Vilay", "Practitioner/${group.id(VILAY)}", CHW_GROUP)
        Persona.CLINICIAN ->
          Triple("Chanthason", "Practitioner/${group.id(CHANTHASON)}", CLINICIAN_GROUP)
        Persona.FATHER ->
          Triple("Bounmy", "Patient/${group.id("TrustDemoBounmyPatient")}", FAMILY_GROUP)
        Persona.MOTHER ->
          Triple("Khamla", "Patient/${group.id("TrustDemoKhamlaPatient")}", FAMILY_GROUP)
      }
    put("username", username)
    put("enabled", true)
    put("emailVerified", true)
    put("firstName", group.named(given))
    put("lastName", LAST_NAME)
    put("email", "$username@$EMAIL_DOMAIN")
    put(
      "attributes",
      buildJsonObject {
        put("codelabGroup", JsonArray(listOf(JsonPrimitive("${group.number}"))))
        put("fhirUser", JsonArray(listOf(JsonPrimitive(fhirUser))))
      },
    )
    put("groups", buildJsonArray { add(JsonPrimitive(realmGroup)) })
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

  private companion object {
    const val VILAY = "TrustDemoVilay"
    const val CHANTHASON = "TrustDemoChanthason"
  }
}
