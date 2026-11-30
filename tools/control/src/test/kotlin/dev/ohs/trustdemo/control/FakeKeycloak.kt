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
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.content.OutgoingContent
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** The characters Keycloak's `person-name-prohibited-characters` validator refuses in a name. */
private const val PROHIBITED = "<>&\"$%!#?§;*~/\\|^=[]{}()"

/** A just-enough Keycloak: the token endpoint, user search, creation, lookup and deletion. */
class FakeKeycloak(existing: List<JsonObject> = emptyList()) {
  val users = existing.map(::withId).toMutableList()
  val forms = mutableListOf<String>()

  private val engine = MockEngine { request ->
    val path = request.url.encodedPath
    val json = headersOf(HttpHeaders.ContentType, "application/json")
    val byId = path.removePrefix("/admin/realms/onesa/users/")
    when {
      path == "/realms/onesa/protocol/openid-connect/token" -> {
        forms += (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
        respond("""{"access_token":"fake"}""", headers = json)
      }
      request.method == HttpMethod.Get && path == "/admin/realms/onesa/users" ->
        respond(JsonArray(page(request.url.parameters)).toString(), headers = json)
      request.method == HttpMethod.Get && path.startsWith("/admin/realms/onesa/users/") ->
        users.firstOrNull { it.text("id") == byId }?.let { respond(it.toString(), headers = json) }
          ?: respond("", HttpStatusCode.NotFound)
      request.method == HttpMethod.Post && path == "/admin/realms/onesa/users" -> {
        val user = withId(Json.parseToJsonElement((request.body as TextContent).text).jsonObject)
        if (
          listOf("firstName", "lastName").any { user.text(it).orEmpty().any(PROHIBITED::contains) }
        ) {
          return@MockEngine respond("", HttpStatusCode.BadRequest)
        }
        users += user
        respond(
          "",
          HttpStatusCode.Created,
          headersOf(HttpHeaders.Location, "http://keycloak.test$path/${user.text("id")}"),
        )
      }
      request.method == HttpMethod.Delete && path.startsWith("/admin/realms/onesa/users/") ->
        if (users.removeAll { it.text("id") == byId }) respond("", HttpStatusCode.NoContent)
        else respond("", HttpStatusCode.NotFound)
      else -> error("unexpected ${request.method} ${request.url}")
    }
  }

  val admin = KeycloakAdmin("http://keycloak.test", "onesa", "trust-demo-cli", "secret", engine)

  /** The usernames of every user, in creation order. */
  val usernames: List<String>
    get() = users.map { it.getValue("username").jsonPrimitive.content }

  private fun page(params: Parameters): List<JsonObject> {
    val name = params["username"]
    val linked = params["q"]?.substringAfter("fhirUser:")
    val first = params["first"]?.toInt() ?: 0
    val max = params["max"]?.toInt() ?: Int.MAX_VALUE
    return users
      .filter { name == null || it.text("username") == name }
      .filter { linked == null || it.attribute("fhirUser") == linked }
      .drop(first)
      .take(max)
  }

  private fun withId(user: JsonObject) =
    if (user.containsKey("id")) user
    else JsonObject(user + ("id" to JsonPrimitive(UUID.randomUUID().toString())))

  private fun JsonObject.attribute(name: String) =
    this["attributes"]?.jsonObject?.get(name)?.jsonArray?.singleOrNull()?.jsonPrimitive?.content
}
