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

import dev.ohs.fhir.model.r4.Resource
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

/** Tag and identifier system marking a record as belonging to a codelab group. */
const val GROUP_SYSTEM = "http://ohs.dev/fhir/trust-demo/codelab-group"

private const val DEFAULT_FACILITY = "Organization/TrustDemoLomaruDhc"
private val DEFAULT_KESARO_ACCOUNTS = listOf("TrustDemoKesaroHospital", "TrustDemoKesaroClinic")
private val SHARED_TYPES =
  setOf(
    "Organization",
    "Location",
    "Practitioner",
    "PractitionerRole",
    "ConceptMap",
    "CodeSystem",
    "ValueSet",
    "Device",
    "Subscription",
  )

/** The demo's cast who sign in. */
enum class Persona {
  CHW,
  CLINICIAN,
  FATHER,
  MOTHER,
}

/** A numbered, walled-off copy of the demo's cast. */
data class CodelabGroup(val number: Int) {
  /** The group's copy of a default record id. */
  fun id(defaultId: String): String = "$defaultId-g$number"

  /** A default given name made unique to the group. */
  fun named(given: String): String = "$given$number"

  val hospitalNumber: String
    get() = "CRH-HN-G$number-104377"

  val logins: Map<Persona, String>
    get() =
      mapOf(
        Persona.CHW to "vilay$number",
        Persona.CLINICIAN to "chanthason$number",
        Persona.FATHER to "bounmy$number",
        Persona.MOTHER to "khamla$number",
      )

  val ananEmail: String
    get() = "anan$number@kesaro.example"
}

/** The records one run touches: the default demo, or a single group's copy of it. */
data class Scope(val group: CodelabGroup?, val facility: String, val kesaroAccounts: List<String>) {
  /**
   * Search parameters narrowing [type] to this scope's Onesa facility; empty for shared types. A
   * Bundle has none: search it with [searchScoped].
   */
  fun onesaParams(type: String): Map<String, String> {
    val param =
      when (type) {
        "Bundle" -> throw IllegalArgumentException("Bundles are scoped by FhirServer.searchScoped")
        "Patient" -> "organization"
        "Group" -> "member:Patient.organization"
        "QuestionnaireResponse" -> "subject:Patient.organization"
        in SHARED_TYPES -> return emptyMap()
        else -> "patient.organization"
      }
    return mapOf(param to facility)
  }

  companion object {
    fun default(): Scope = Scope(null, DEFAULT_FACILITY, DEFAULT_KESARO_ACCOUNTS)

    fun of(group: CodelabGroup): Scope =
      Scope(group, group.id(DEFAULT_FACILITY), DEFAULT_KESARO_ACCOUNTS.map(group::id))
  }
}

/**
 * [type] records matching [params] within [scope]. A summary Bundle has no patient search on the
 * server, so Bundles are kept by the patient their first entry's Composition is about.
 */
suspend fun FhirServer.searchScoped(
  scope: Scope,
  type: String,
  params: Map<String, String> = emptyMap(),
): List<Resource> {
  if (type != "Bundle") return searchAll(type, params + scope.onesaParams(type))
  val patients =
    searchAll("Patient", scope.onesaParams("Patient")).map { "Patient/${it.id}" }.toSet()
  return searchAll(type, params).filter { bundle ->
    val first = bundle.fields()["entry"]?.jsonArray?.firstOrNull()?.jsonObject?.get("resource")
    first?.jsonObject?.let {
      it.text("resourceType") == "Composition" &&
        it["subject"]?.jsonObject?.text("reference") in patients
    } == true
  }
}
