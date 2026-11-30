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
package dev.ohs.trustdemo.onesa.data.registration

import dev.ohs.fhir.engine.FhirEngineConfiguration
import dev.ohs.fhir.engine.FhirEngineProvider
import dev.ohs.fhir.engine.sync.createDataStore
import dev.ohs.fhir.model.r4.QuestionnaireResponse
import dev.ohs.fhir.model.r4.Resource
import dev.ohs.trustdemo.onesa.data.repository.FhirEngineRepository
import dev.ohs.trustdemo.onesa.data.repository.FhirRepository
import dev.ohs.trustdemo.onesa.data.repository.GroupRepository
import dev.ohs.trustdemo.onesa.data.repository.InMemorySampleFhirRepository
import dev.ohs.trustdemo.onesa.data.sync.Outbox
import dev.ohs.trustdemo.onesa.util.FhirJson
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import java.io.IOException
import java.nio.file.Files
import kotlin.io.path.createTempFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

class RegistrationServiceTest {
  private val repository = InMemorySampleFhirRepository()
  private val server = FakeHousehold()
  private val outbox = outbox(HttpClient(server.engine))
  private val service = service(repository, outbox)

  private fun outbox(client: HttpClient) =
    Outbox(
      dataStore =
        createDataStore {
          createTempFile(suffix = ".preferences_pb").toFile().apply { deleteOnExit() }.absolutePath
        },
      httpClient = client,
      baseUrl = "http://gateway/fhir",
      accessToken = { "token" },
    )

  private fun service(
    repository: FhirRepository,
    outbox: Outbox,
    refresh: suspend () -> Boolean = { true },
  ) =
    RegistrationService(
      repository = repository,
      scannedCards = ScannedCards(),
      session = { RegistrationSession("token", "vilay", "lomaru-dhc") },
      outbox = outbox,
      refresh = refresh,
      clock = { Instant.parse("2026-11-14T03:00:00Z") },
    )

  private val noSignal = HttpClient(MockEngine { throw IOException("no signal") })

  private val firstChild =
    """{"resourceType":"Patient","id":"somsak","gender":"male","meta":{"versionId":"1"},
      "name":[{"family":"Sengmany","given":["Somsak"]}]}"""

  private val group =
    """{"resourceType":"Group","id":"house","type":"person","actual":true,"quantity":3,
      "meta":{"versionId":"1"},
      "identifier":[{"system":"http://smart.who.int/trust-demo/sid/onesa-household-id","value":"HH-1"}],
      "managingEntity":{"reference":"RelatedPerson/bounmy-rp"},
      "member":[{"entity":{"reference":"Patient/bounmy"}},{"entity":{"reference":"Patient/khamla"}},
                {"entity":{"reference":"Patient/somsak"}}]}"""

  private val bounmy =
    """{"resourceType":"Patient","id":"bounmy","gender":"male","meta":{"versionId":"1"},
      "link":[{"other":{"reference":"RelatedPerson/bounmy-rp"},"type":"seealso"}],
      "name":[{"family":"Sengmany","given":["Bounmy"]}]}"""

  private val khamla =
    """{"resourceType":"Patient","id":"khamla","meta":{"versionId":"1"},
      "name":[{"family":"Sengmany","given":["Khamla"]}]}"""

  private suspend fun synced() {
    listOf(group, bounmy, khamla, firstChild).forEach {
      repository.upsert(FhirJson.instance.decodeFromString(Resource.serializer(), it))
      server.store(it)
    }
  }

  private fun form(given: String, mother: String? = "khamla", father: String? = "bounmy") =
    FhirJson.instance.decodeFromString(
      Resource.serializer(),
      """{"resourceType":"QuestionnaireResponse","status":"completed","item":[
        {"linkId":"household","answer":[{"valueString":"HH-1"}]},
        {"linkId":"given","answer":[{"valueString":"$given"}]},
        {"linkId":"family","answer":[{"valueString":"Sengmany"}]},
        {"linkId":"sex","answer":[{"valueCoding":{"code":"female"}}]},
        {"linkId":"birthDate","answer":[{"valueDate":"2026-11-14"}]},
        ${parent("mother", mother)}
        ${parent("father", father)}
        {"linkId":"relationship","answer":[{"valueCoding":{"code":"MTH"}}]}]}""",
    ) as QuestionnaireResponse

  private fun parent(linkId: String, id: String?) =
    id?.let { """{"linkId":"$linkId","answer":[{"valueCoding":{"code":"$it"}}]},""" }.orEmpty()

  @Test
  fun aNewbornWithOneParentRegisters() = runTest {
    synced()

    service.register("house", form("Noy", mother = null), key = "one")

    val child =
      server.resources.values.single { it.text("resourceType") == "Patient" && it.isNew() }
    assertEquals(
      listOf("FTH"),
      child.getValue("contact").jsonArray.map { it.jsonObject.roleCode() },
    )
    val related = server.resources.filterKeys { it.startsWith("RelatedPerson/") }
    assertEquals(listOf("FTH"), related.values.map { it.roleCode() })
    assertEquals(
      related.keys.single(),
      server.resources
        .getValue("Group/house")
        .getValue("managingEntity")
        .jsonObject
        .text("reference"),
    )
    assertTrue("Patient/khamla" !in server.attempts.single())
    assertEquals(4, server.resources.getValue("Group/house").getValue("member").jsonArray.size)
  }

  @Test
  fun aHouseholdMadeOnThisPhoneIsSyncedBeforeTheNewborn() = runTest {
    fun local(json: String) = FhirJson.instance.decodeFromString(Resource.serializer(), json)
    listOf(group, bounmy, khamla, firstChild).forEach {
      repository.upsert(local(it.replace(""""meta":{"versionId":"1"},""", "")))
      server.store(it)
    }
    val download: suspend () -> Boolean = {
      server.resources.values.forEach { repository.upsert(local(it.toString())) }
      true
    }
    val syncing = service(repository, outbox, refresh = download)

    syncing.register("house", form("Noy"), key = "made-here")

    assertEquals(4, server.resources.getValue("Group/house").getValue("member").jsonArray.size)
  }

  @Test
  fun aNewbornWithNoParentIsRefused() = runTest {
    synced()

    val refusal =
      assertFailsWith<AnswersRefusedException> {
        service.register("house", form("Noy", mother = null, father = null), key = "none")
      }

    assertEquals("Name at least one parent or guardian: the mother or the father.", refusal.message)
    assertTrue(server.attempts.isEmpty())
  }

  @Test
  fun theFormOffersTheHouseholdAndNamesTheFatherItKnows() = runTest {
    synced()

    val options = service.parentOptions("house").map { it.getValue("valueCoding").jsonObject }
    val answers = service.initialAnswers("house")

    assertEquals(listOf("bounmy", "khamla", "somsak"), options.map { it.text("code") })
    assertEquals("Bounmy Sengmany", options.first().text("display"))
    assertEquals(
      "bounmy",
      answers.getValue("father").getValue("valueCoding").jsonObject.text("code"),
    )
    assertEquals(null, answers["mother"])
  }

  @Test
  fun aSpouseLinkPutsNoParentOnRecord() = runTest {
    listOf(
        """{"resourceType":"Group","id":"couple","type":"person","actual":true,
          "member":[{"entity":{"reference":"Patient/husband"}},{"entity":{"reference":"Patient/wife"}}]}""",
        """{"resourceType":"Patient","id":"husband","gender":"male",
          "link":[{"other":{"reference":"RelatedPerson/husband-spouse"},"type":"seealso"}]}""",
        """{"resourceType":"Patient","id":"wife","gender":"female",
          "link":[{"other":{"reference":"RelatedPerson/wife-spouse"},"type":"seealso"}]}""",
        """{"resourceType":"RelatedPerson","id":"husband-spouse","patient":{"reference":"Patient/wife"},
          "relationship":[{"coding":[{"system":"http://terminology.hl7.org/CodeSystem/v3-RoleCode","code":"SPS"}]}]}""",
        """{"resourceType":"RelatedPerson","id":"wife-spouse","patient":{"reference":"Patient/husband"},
          "relationship":[{"coding":[{"system":"http://terminology.hl7.org/CodeSystem/v3-RoleCode","code":"SPS"}]}]}""",
      )
      .forEach { repository.upsert(FhirJson.instance.decodeFromString(Resource.serializer(), it)) }

    val answers = service.initialAnswers("couple")

    assertEquals(null, answers["mother"])
    assertEquals(null, answers["father"])
  }

  @Test
  fun aSecondNewbornHasOnlyItsParents() = runTest {
    synced()

    service.register("house", form("Noy"), key = "second")

    val child =
      server.resources.values.single { it.text("resourceType") == "Patient" && it.isNew() }
    val contacts = child.getValue("contact").jsonArray.map { it.jsonObject }
    assertEquals(listOf("MTH", "FTH"), contacts.map { it.roleCode() })
    val related = server.resources.filterKeys { it.startsWith("RelatedPerson/") }.values
    assertEquals(listOf("MTH", "FTH"), related.map { it.roleCode() })
    assertTrue("Patient/somsak" !in server.attempts.single())
    assertEquals(4, server.resources.getValue("Group/house").getValue("member").jsonArray.size)
  }

  @Test
  fun aRetriedRegistrationWritesOneChild() = runTest {
    synced()
    server.failNext = HttpStatusCode.InternalServerError

    assertTrue(service.register("house", form("Noy"), key = "k1").waiting)
    outbox.send()

    assertEquals(
      1,
      server.resources.values.count { it.isNew() && it.text("resourceType") == "Patient" },
    )
    assertEquals(server.attempts[0], server.attempts[1])
    assertEquals(emptyList(), outbox.entries())
  }

  @Test
  fun aRetryOnAFreshCopyRewritesTheSameChild() = runTest {
    synced()
    server.loseNextReply = true
    service.register("house", form("Noy"), key = "k4")
    server.resources.values.forEach {
      repository.upsert(FhirJson.instance.decodeFromJsonElement(Resource.serializer(), it))
    }

    service.register("house", form("Noy"), key = "k4")

    assertEquals(
      1,
      server.resources.values.count { it.isNew() && it.text("resourceType") == "Patient" },
    )
    assertEquals(4, server.resources.getValue("Group/house").getValue("member").jsonArray.size)
    assertEquals(2, server.resources.getValue("Patient/bounmy").getValue("link").jsonArray.size)
  }

  @Test
  fun aLostReplyThenARetryWritesOneChild() = runTest {
    synced()
    server.loseNextReply = true

    assertTrue(service.register("house", form("Noy"), key = "k2").waiting)
    outbox.send()

    assertEquals(
      1,
      server.resources.values.count { it.isNew() && it.text("resourceType") == "Patient" },
    )
    assertEquals(server.attempts[0], server.attempts[1])
    assertEquals(emptyList(), outbox.entries())
  }

  @Test
  fun aChangedHouseholdIsNotOverwritten() = runTest {
    synced()
    server.store(group.replace("\"versionId\":\"1\"", "\"versionId\":\"2\""))
    val before = server.resources.toMap()

    assertFailsWith<HouseholdChangedException> {
      service.register("house", form("Noy"), key = "k3")
    }

    assertEquals(before, server.resources)
    assertEquals(emptyList(), outbox.entries())
  }

  @Test
  fun aRegistrationSavedOfflineWaitsInTheOutbox() = runTest {
    synced()
    val waiting = outbox(noSignal)
    val offline = service(repository, waiting)
    val transaction = offline.preview("house", form("Noy"), key = "k5")

    assertTrue(offline.register("house", form("Noy"), key = "k5").waiting)

    val entry = waiting.entries().single()
    assertEquals(transaction, entry.transaction)
    assertEquals(null, entry.refused)
  }

  @Test
  fun theSavedChildShowsInTheHouseholdBeforeUpload() = runTest {
    if (FhirEngineProvider.isNotInitialized()) {
      FhirEngineProvider.init(
        FhirEngineConfiguration(
          storageDirectory = Files.createTempDirectory("registration-test").toString()
        )
      )
    }
    val engine = FhirEngineProvider.getInstance()
    engine.clearDatabase()
    val local = FhirEngineRepository(engine)
    local.storeAsSynced(
      listOf(group, bounmy, khamla, firstChild).map {
        FhirJson.instance.decodeFromString(Resource.serializer(), it)
      }
    )

    val saved = service(local, outbox(noSignal)).register("house", form("Noy"), key = "k6")

    val members = GroupRepository(local).getGroupProfile("house").members
    assertEquals(4, members.size)
    assertEquals(saved.patientId, members.single { it.memberGivenName == "Noy" }.memberId)
    listOf("Patient", "RelatedPerson", "Group", "QuestionnaireResponse").forEach {
      assertEquals(emptyList(), local.unsynced(it), it)
    }
  }

  private fun JsonObject.text(name: String) = get(name)?.jsonPrimitive?.content

  private fun JsonObject.isNew() = text("id") !in setOf("bounmy", "khamla", "somsak")

  private fun JsonObject.roleCode(): String =
    getValue("relationship")
      .jsonArray
      .single()
      .jsonObject
      .getValue("coding")
      .jsonArray
      .single()
      .jsonObject
      .getValue("code")
      .jsonPrimitive
      .content
}

/**
 * The gateway's household: records with versions, `If-Match` honoured, a transaction all or
 * nothing.
 */
private class FakeHousehold {
  val resources = linkedMapOf<String, JsonObject>()
  val attempts = mutableListOf<List<String>>()
  var failNext: HttpStatusCode? = null
  var loseNextReply = false

  fun store(json: String) {
    val resource = FhirJson.instance.parseToJsonElement(json).jsonObject
    resources[
      "${resource.getValue("resourceType").jsonPrimitive.content}/${resource.getValue("id").jsonPrimitive.content}"] =
      resource
  }

  val engine = MockEngine { request ->
    if (request.method == HttpMethod.Get) {
      val found = resources[request.url.encodedPath.substringAfter("/fhir/")]
      return@MockEngine if (found == null) respond("{}", HttpStatusCode.NotFound)
      else respond(found.toString(), HttpStatusCode.OK)
    }
    val entries =
      FhirJson.instance
        .parseToJsonElement((request.body as TextContent).text)
        .jsonObject
        .getValue("entry")
        .jsonArray
        .map { it.jsonObject }
    val urls =
      entries.map { it.getValue("request").jsonObject.getValue("url").jsonPrimitive.content }
    attempts += urls
    val failure = failNext
    if (failure != null) {
      failNext = null
      return@MockEngine respond("{}", failure)
    }
    val moved =
      entries.any { entry ->
        val request = entry.getValue("request").jsonObject
        val expected = request["ifMatch"]?.jsonPrimitive?.content?.removePrefix("W/")?.trim('"')
        expected != null &&
          resources[request.getValue("url").jsonPrimitive.content]?.version() != expected
      }
    if (moved) return@MockEngine respond("{}", HttpStatusCode.PreconditionFailed)
    entries.forEach { entry ->
      val url = entry.getValue("request").jsonObject.getValue("url").jsonPrimitive.content
      val next = ((resources[url]?.version()?.toInt() ?: 0) + 1).toString()
      val body = entry.getValue("resource").jsonObject
      resources[url] = JsonObject(body + ("meta" to buildJsonObject { put("versionId", next) }))
    }
    if (loseNextReply) {
      loseNextReply = false
      throw IOException("the reply was lost")
    }
    respond(
      """{"resourceType":"Bundle","type":"transaction-response"}""",
      HttpStatusCode.OK,
      headersOf(HttpHeaders.ContentType, "application/fhir+json"),
    )
  }

  private fun JsonObject.version(): String? =
    this["meta"]?.jsonObject?.get("versionId")?.jsonPrimitive?.content
}
