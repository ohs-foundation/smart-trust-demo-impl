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

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * A just-enough HAPI: records by type and id, with search, update, expunge, transaction create and
 * delete, and batch delete answering each entry; a delete of a record in [refusedDeletes] is
 * answered 409. Like HAPI, search follows chained references and matches names by prefix; it
 * refuses a parameter it cannot evaluate rather than ignore it.
 */
class FakeStoryHapi(records: List<JsonObject> = emptyList()) {
  val stored = records.associateBy { "${it.text("resourceType")}/${it.text("id")}" }.toMutableMap()
  val refusedDeletes = mutableSetOf<String>()

  private val engine = MockEngine { request ->
    val parts = request.url.encodedPath.removePrefix("/fhir").trim('/').split('/')
    val body = (request.body as? TextContent)?.text.orEmpty()
    when {
      request.method == HttpMethod.Get ->
        respond(search(parts[0], request.url.parameters.entries()), headers = fhirJson)
      request.method == HttpMethod.Put -> {
        stored["${parts[0]}/${parts[1]}"] = Json.parseToJsonElement(body).jsonObject
        respond(body, headers = fhirJson)
      }
      request.method == HttpMethod.Post && parts[0] == "\$expunge" -> {
        stored.clear()
        respond("{}", headers = fhirJson)
      }
      request.method == HttpMethod.Post &&
        Json.parseToJsonElement(body).jsonObject.text("type") == "batch" -> {
        val answers =
          Json.parseToJsonElement(body).jsonObject.getValue("entry").jsonArray.map {
            val url = it.jsonObject.getValue("request").jsonObject.text("url")!!
            when {
              url in refusedDeletes -> "409 Conflict"
              stored.remove(url) == null -> "404 Not Found"
              else -> "204 No Content"
            }
          }
        val entries = answers.joinToString(",") { """{"response":{"status":"$it"}}""" }
        respond(
          """{"resourceType":"Bundle","type":"batch-response","entry":[$entries]}""",
          headers = fhirJson,
        )
      }
      request.method == HttpMethod.Post -> {
        Json.parseToJsonElement(body).jsonObject.getValue("entry").jsonArray.forEach {
          val entry = it.jsonObject
          val call = entry.getValue("request").jsonObject
          if (call.text("method") == "DELETE") {
            checkNotNull(stored.remove(call.text("url"))) { "404: no ${call.text("url")}" }
          } else {
            val resource = entry.getValue("resource").jsonObject
            val key =
              if (call.text("method") == "PUT") call.text("url")!!
              else "${resource.text("resourceType")}/${UUID.randomUUID()}"
            stored[key] = JsonObject(resource + ("id" to JsonPrimitive(key.substringAfter('/'))))
          }
        }
        respond("""{"resourceType":"Bundle","type":"transaction-response"}""", headers = fhirJson)
      }
      else -> error("unexpected ${request.method} ${request.url}")
    }
  }

  val server = FhirServer("http://hapi.test/fhir", { null }, engine)

  private fun search(type: String, params: Set<Map.Entry<String, List<String>>>): String {
    require(type != "Bundle" || params.none { "patient" in it.key || "organization" in it.key }) {
      "400: Bundle has no patient search"
    }
    val filters = params.filterNot { it.key == "_count" }
    val matches =
      stored
        .filterKeys { it.startsWith("$type/") }
        .values
        .filter { record ->
          filters.all { (name, values) -> record.matches(name, values.single()) }
        }
    return buildJsonObject {
        put("resourceType", "Bundle")
        put("type", "searchset")
        put("entry", JsonArray(matches.map { buildJsonObject { put("resource", it) } }))
      }
      .toString()
  }

  private fun JsonObject.matches(name: String, value: String): Boolean {
    val values = value.split(',')
    if ('.' in name) {
      val (link, rest) = name.split('.', limit = 2)
      return linked(link).any { it.matches(rest, value) }
    }
    return when (name) {
      "_id" -> text("id") == value
      "_profile" ->
        this["meta"]?.jsonObject?.get("profile")?.jsonArray.orEmpty().any {
          it is JsonPrimitive && it.content == value
        }
      "identifier" -> identifiers().any { it in values }
      "patient" -> patients().any { it.removePrefix("Patient/") in values }
      "subject" -> references("subject").any { it in values }
      "target" -> references("target").any { it in values }
      "organization" -> text("managingOrganization", "reference") in values
      "managing-entity" -> text("managingEntity", "reference") in values
      "member" -> value in members()
      "family" -> names().any { it.text("family")?.startsWith(value, ignoreCase = true) == true }
      "given" ->
        names().any { name ->
          name["given"]?.jsonArray.orEmpty().any {
            it is JsonPrimitive && it.content.startsWith(value, ignoreCase = true)
          }
        }
      "code" ->
        this["code"]?.jsonObject?.get("coding")?.jsonArray.orEmpty().any {
          val coding = it.jsonObject
          value == "${coding.text("system")}|${coding.text("code")}" || value == coding.text("code")
        }
      "questionnaire",
      "status",
      "outcome" -> text(name) == value
      else -> error("FakeStoryHapi cannot search by $name")
    }
  }

  /**
   * The records a chained search follows: `patient`, or a reference narrowed as `subject:Patient`.
   */
  private fun JsonObject.linked(link: String): List<JsonObject> {
    val type = link.substringAfter(':', "")
    val targets =
      when (val field = link.substringBefore(':')) {
        "patient" -> patients()
        "member" -> members()
        else -> references(field)
      }
    return targets.filter { type.isEmpty() || it.startsWith("$type/") }.mapNotNull { stored[it] }
  }

  private fun JsonObject.text(field: String, name: String) = this[field]?.jsonObject?.text(name)

  private fun JsonObject.patients() =
    when (text("resourceType")) {
      "AuditEvent" ->
        this["entity"]?.jsonArray.orEmpty().mapNotNull { it.jsonObject.text("what", "reference") }
      else -> references(PATIENT_FIELDS[text("resourceType")] ?: "patient")
    }.filter { it.startsWith("Patient/") }

  private fun JsonObject.references(field: String): List<String> =
    when (val element = this[field]) {
      is JsonArray -> element.mapNotNull { (it as? JsonObject)?.text("reference") }
      is JsonObject -> listOfNotNull(element.text("reference"))
      else -> emptyList()
    }

  private fun JsonObject.members() =
    this["member"]?.jsonArray.orEmpty().mapNotNull {
      it.jsonObject["entity"]?.jsonObject?.text("reference")
    }

  private fun JsonObject.names() = this["name"]?.jsonArray.orEmpty().map { it.jsonObject }

  private companion object {
    val fhirJson = headersOf(HttpHeaders.ContentType, "application/fhir+json")

    /** The field R4's `patient` search parameter reads, for the types where it is not `patient`. */
    val PATIENT_FIELDS =
      mapOf(
        "QuestionnaireResponse" to "subject",
        "ServiceRequest" to "subject",
        "List" to "subject",
        "Task" to "for",
        "Provenance" to "target",
        "Condition" to "subject",
        "MedicationStatement" to "subject",
        "Observation" to "subject",
      )
  }
}
