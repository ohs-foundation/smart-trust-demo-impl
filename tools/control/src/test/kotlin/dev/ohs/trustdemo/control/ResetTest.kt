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
import com.github.ajalt.clikt.core.UsageError
import dev.ohs.fhir.model.r4.Bundle
import dev.ohs.fhir.model.r4.Resource
import dev.ohs.fhir.model.r4.Subscription
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlin.io.path.createTempDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

class FakeHapi {
  val stored = mutableMapOf<String, Resource>()
  var expunges = 0

  private val engine = MockEngine { request ->
    val path = request.url.encodedPath.removePrefix("/fhir")
    when {
      request.method == HttpMethod.Get && path == "/metadata" -> respond("{}", headers = fhirJson)
      request.method == HttpMethod.Post && path == "/\$expunge" -> {
        expunges++
        stored.clear()
        respond("{}", headers = fhirJson)
      }
      request.method == HttpMethod.Post && path == "" -> {
        val body = (request.body as TextContent).text
        val bundle = Json.decodeFromString(Resource.serializer(), body) as Bundle
        bundle.entry.forEach { entry ->
          val resource = checkNotNull(entry.resource)
          stored["${resource.resourceType()}/${resource.id}"] = resource
        }
        respond(body, headers = fhirJson)
      }
      else -> error("unexpected ${request.method} ${request.url}")
    }
  }

  val server = FhirServer("http://hapi.test/fhir", { null }, engine)

  private companion object {
    val fhirJson = headersOf(HttpHeaders.ContentType, "application/fhir+json")
  }
}

private const val WATCH_PORT = 18090
private const val CLIENT_ORIGIN = "http://client.test:8480"
private val MEDPLUM_STORY_TYPES =
  listOf("Patient", "Immunization", "DocumentReference", "Provenance", "AuditEvent")

/** The default demo and its codelab groups on one HAPI, one Medplum and one Keycloak. */
private class Codelab {
  val hapi = FakeStoryHapi()
  val medplum = FakeMedplum()
  val keycloak =
    FakeKeycloak(listOf("vilay", "bounmy").map { buildJsonObject { put("username", it) } })
  val groups =
    CodelabGroups(
      hapi.server,
      medplum.admin,
      GroupLogins(hapi.server, keycloak.admin, "pw"),
      keycloak.admin,
      "pw",
    )
  val families = Families(hapi.server, keycloak.admin, "pw", groups)
  val reset =
    Reset(
      hapi.server,
      medplum.admin,
      "pw",
      createTempDirectory(),
      WATCH_PORT,
      CLIENT_ORIGIN,
      groups,
    )

  fun registerHousehold(group: CodelabGroup?) {
    fun id(base: String) = group?.id(base) ?: base
    val facility = (group?.let(Scope::of) ?: Scope.default()).facility
    listOf(
        """{"resourceType":"Patient","id":"${id("Mother")}",
          "managingOrganization":{"reference":"$facility"},
          "link":[{"other":{"reference":"RelatedPerson/${id("RpMother")}"},"type":"seealso"}]}""",
        """{"resourceType":"Patient","id":"${id("Noy")}",
          "managingOrganization":{"reference":"$facility"}}""",
        """{"resourceType":"RelatedPerson","id":"${id("RpMother")}",
          "patient":{"reference":"Patient/${id("Noy")}"}}""",
        """{"resourceType":"Group","id":"${id("House")}","type":"person","actual":true,
          "managingEntity":{"reference":"RelatedPerson/${id("RpMother")}"},
          "member":[{"entity":{"reference":"Patient/${id("Mother")}"}},
            {"entity":{"reference":"Patient/${id("Noy")}"}}]}""",
        """{"resourceType":"QuestionnaireResponse","id":"${id("Registration")}","status":"completed",
          "subject":{"reference":"Patient/${id("Noy")}"}}""",
        """{"resourceType":"Immunization","id":"${id("Dose")}","status":"completed",
          "vaccineCode":{"text":"BCG"},"occurrenceDateTime":"2026-10-26",
          "patient":{"reference":"Patient/${id("Noy")}"}}""",
        """{"resourceType":"Provenance","id":"${id("DoseProvenance")}",
          "recorded":"2026-10-26T09:00:00Z","agent":[{"who":{"display":"Vilay"}}],
          "target":[{"reference":"Immunization/${id("Dose")}"}]}""",
      )
      .map { Json.parseToJsonElement(it).jsonObject }
      .forEach { hapi.stored["${it.type()}/${it.text("id")}"] = it }
  }

  suspend fun fileReceipt(group: CodelabGroup?) {
    val project = medplum.stored.keys.single { it.startsWith("Project/") }.substringAfter('/')
    val clinic = medplum.admin.accounts(group).last()
    val id = group?.id("Receipt") ?: "Receipt"
    medplum.stored["DocumentReference/$id"] =
      Json.parseToJsonElement(
          """{"resourceType":"DocumentReference","id":"$id","status":"current",
            "meta":{"project":"$project","accounts":[{"reference":"$clinic"}]}}"""
        )
        .jsonObject
  }

  suspend fun ofGroup(record: JsonObject, group: CodelabGroup): Boolean {
    val meta = record["meta"]?.jsonObject ?: return false
    val accounts = medplum.admin.accounts(group)
    return meta["tag"]?.jsonArray.orEmpty().any {
      it.jsonObject.text("system") == GROUP_SYSTEM &&
        it.jsonObject.text("code") == "${group.number}"
    } || meta["accounts"]?.jsonArray.orEmpty().any { it.jsonObject.text("reference") in accounts }
  }

  suspend fun medplumOf(group: CodelabGroup): Map<String, JsonObject> =
    medplum.stored.filter { ofGroup(it.value, group) }
}

private fun JsonObject.type() = text("resourceType")

private fun JsonObject.codelabGroup() =
  this["attributes"]?.jsonObject?.get("codelabGroup")?.jsonArray?.single()?.jsonPrimitive?.content

class ResetTest {
  private val today = LocalDate.of(2026, 11, 14)

  @Test
  fun resetTwiceLeavesOnlyBaseData() = runTest {
    val hapi = FakeHapi()
    val medplum = FakeMedplum()
    val secrets = createTempDirectory()
    repeat(2) {
      Reset(hapi.server, medplum.admin, "password", secrets, WATCH_PORT, CLIENT_ORIGIN).run(today)
    }
    assertEquals(2, hapi.expunges)
    assertEquals(
      Seed.onesaBase(ig).entry.size + Seed.parentRecords(today).entry.size + 1,
      hapi.stored.size,
    )
    assertEquals(2, medplum.stored.keys.count { it.startsWith("DocumentReference/") })
    assertEquals(1, medplum.invites)
    assertEquals(
      medplum.stored.keys.single { it.startsWith("ClientApplication/") }.substringAfter('/'),
      secrets.resolve("medplum-client-id").readText(),
    )
    assertEquals(
      setOf("clinic-viewer.crt", "clinic-viewer.key", "medplum-client-id"),
      secrets.listDirectoryEntries().map { it.name }.toSet(),
    )
  }

  @Test
  fun resetRegistersOneSubscriptionWithNoPayload() = runTest {
    val hapi = FakeHapi()
    repeat(2) {
      Reset(
          hapi.server,
          FakeMedplum().admin,
          "password",
          createTempDirectory(),
          WATCH_PORT,
          CLIENT_ORIGIN,
        )
        .run(today)
    }
    val subscription = hapi.stored.values.filterIsInstance<Subscription>().single()
    assertEquals(WATCH_CRITERIA, subscription.criteria.value)
    assertEquals(
      "http://host.docker.internal:$WATCH_PORT/hook",
      subscription.channel.endpoint?.value,
    )
    assertNull(subscription.channel.payload)
  }

  @Test
  fun resetWritesSomsaksJ1RecordsAsTheClientDoes() = runTest {
    val medplum = resetInto(FakeMedplum())
    val patient = medplum.stored.values.single { it.type() == "Patient" }
    val doses = medplum.stored.values.filter { it.type() == "Immunization" }
    val shift = ChronoUnit.DAYS.between(IG_J3, today)
    val hospital = medplum.stored.entries.single { it.value.igId() == "TrustDemoKesaroHospital" }

    assertEquals(
      "http://smart.who.int/trust-demo/StructureDefinition/TrustDemoTaifafekiPatient",
      patient.profile(),
    )
    assertTrue(patient.hasIdentifier("CRH-HN-68-104377"))
    assertEquals(IG_BIRTH.plusDays(shift).toString(), patient.text("birthDate"))
    assertEquals(
      hospital.key,
      patient.getValue("managingOrganization").jsonObject.text("reference"),
    )
    assertEquals(2, doses.size)
    doses.forEach { dose ->
      assertEquals(
        "http://smart.who.int/trust-demo/StructureDefinition/TrustDemoTaifafekiImmunization",
        dose.profile(),
      )
      assertEquals("completed", dose.text("status"))
      assertTrue(dose.text("occurrenceDateTime")!!.startsWith(IG_BIRTH.plusDays(shift).toString()))
      assertEquals(
        "Patient/${patient.text("id")}",
        dose.getValue("patient").jsonObject.text("reference"),
      )
      assertEquals(
        medplum.stored.entries.single { it.value.igId() == "TrustDemoAnan" }.key,
        dose
          .getValue("performer")
          .jsonArray
          .single()
          .jsonObject
          .getValue("actor")
          .jsonObject
          .text("reference"),
      )
    }
    assertEquals(2, medplum.stored.keys.count { it.startsWith("DocumentReference/") })
  }

  @Test
  fun resetMeetsJ1AndLeavesJ2Next() = runTest {
    val medplum = resetInto(FakeMedplum())
    val state = stateOf(medplum, today)
    assertTrue(state.isDone(Step.J1))
    assertEquals(2, state.metCount(Step.J1))
    assertEquals(Step.J2, StepEngine.currentStep(state))
  }

  @Test
  fun resetTwiceLeavesOneSomsakAndTwoDoses() = runTest {
    val medplum = FakeMedplum()
    repeat(2) { resetInto(medplum) }
    assertEquals(1, medplum.stored.values.count { it.type() == "Patient" })
    assertEquals(2, medplum.stored.values.count { it.type() == "Immunization" })
  }

  @Test
  fun beforeJ1WritesNoSomsak() = runTest {
    val medplum = resetInto(FakeMedplum(), beforeJ1 = true)
    assertTrue(medplum.stored.values.none { it.type() in listOf("Patient", "Immunization") })
    assertEquals(Step.J1, StepEngine.currentStep(stateOf(medplum, today)))
  }

  @Test
  fun resettingOneGroupLeavesTheOthers() = runTest {
    val one = CodelabGroup(1)
    val two = CodelabGroup(2)
    val codelab = Codelab()
    codelab.reset.run(today)
    codelab.groups.add(2, today)
    val startOfTwo = codelab.hapi.stored.filterKeys { it.endsWith("-g2") }
    listOf(null, one, two).forEach {
      codelab.registerHousehold(it)
      codelab.fileReceipt(it)
    }
    codelab.families.add("Mother", "nina")
    codelab.families.add("Mother-g1", "noy1", one)
    codelab.families.add("Mother-g2", "noy2", two)
    codelab.hapi.stored.remove("Condition/TrustDemoBounmyHypertension-g2")
    val hapiBefore = codelab.hapi.stored.toMap()
    val medplumBefore = codelab.medplum.stored.toMap()
    val medplumOfTwo = codelab.medplumOf(two)
    val usersBefore = codelab.keycloak.users.toList()

    codelab.reset.run(today, group = two)

    val ofTwo = { key: String -> key.endsWith("-g2") }
    assertEquals(
      hapiBefore.filterKeys { !ofTwo(it) },
      codelab.hapi.stored.filterKeys { !ofTwo(it) },
    )
    assertEquals(startOfTwo, codelab.hapi.stored.filterKeys(ofTwo))
    val medplumOfTwoAfter = codelab.medplumOf(two)
    assertEquals(
      medplumBefore.filterKeys { it !in medplumOfTwo },
      codelab.medplum.stored.filterKeys { it !in medplumOfTwoAfter },
    )
    val story = { key: String -> key.substringBefore('/') in MEDPLUM_STORY_TYPES }
    assertEquals(
      medplumOfTwo.filterKeys { !story(it) },
      medplumOfTwoAfter.filterKeys { !story(it) },
    )
    assertEquals(
      listOf("DocumentReference", "DocumentReference", "Immunization", "Immunization", "Patient"),
      medplumOfTwoAfter.filterKeys(story).values.mapNotNull { it.type() }.sorted(),
    )
    assertTrue(
      medplumOfTwoAfter.values.single { it.type() == "Patient" }.hasIdentifier(two.hospitalNumber)
    )
    assertEquals(
      usersBefore.filter { it.codelabGroup() != "2" },
      codelab.keycloak.users.filter { it.codelabGroup() != "2" },
    )
    assertEquals(
      usersBefore.filter { it.text("username") in two.logins.values },
      codelab.keycloak.users.filter { it.codelabGroup() == "2" },
    )
  }

  @Test
  fun aFullResetReseedsEveryGroup() = runTest {
    val one = CodelabGroup(1)
    val two = CodelabGroup(2)
    val codelab = Codelab()
    codelab.reset.run(today)
    codelab.groups.add(2, today)
    val start = codelab.hapi.stored.toMap()
    val logins = codelab.keycloak.admin.codelabGroups()
    listOf(null, one, two).forEach {
      codelab.registerHousehold(it)
      codelab.fileReceipt(it)
    }
    codelab.families.add("Mother-g1", "noy1", one)

    codelab.reset.run(today)

    assertEquals(start, codelab.hapi.stored)
    assertEquals(logins, codelab.keycloak.admin.codelabGroups())
    val patients = codelab.medplum.stored.values.filter { it.type() == "Patient" }
    assertEquals(
      listOf(HOSPITAL_NUMBER.substringAfter('|'), one.hospitalNumber, two.hospitalNumber).sorted(),
      patients
        .map { patient ->
          patient.identifiers().single { it.startsWith("$HOSPITAL_NUMBER_SYSTEM|") }
        }
        .map { it.substringAfter('|') }
        .sorted(),
    )
    assertEquals(6, codelab.medplum.stored.keys.count { it.startsWith("DocumentReference/") })
  }

  @Test
  fun aFullResetSkipsAGroupWithoutItsLogins() = runTest {
    val codelab = Codelab()
    codelab.reset.run(today)
    codelab.groups.add(2, today)
    val start = codelab.hapi.stored.toMap()
    codelab.keycloak.admin.create(
      Json.parseToJsonElement("""{"username":"stray","attributes":{"codelabGroup":["9"]}}""")
        .jsonObject
    )

    val skipped = codelab.reset.run(today)

    assertEquals(
      listOf(
        "Skipped group 9: Keycloak has no vilay9, chanthason9, bounmy9, khamla9 — " +
          "run `trust-demo groups add` to complete it"
      ),
      skipped,
    )
    assertEquals(start, codelab.hapi.stored)
    assertEquals(
      listOf(HOSPITAL_NUMBER.substringAfter('|'), "CRH-HN-G1-104377", "CRH-HN-G2-104377"),
      codelab.medplum.stored.values
        .filter { it.type() == "Patient" }
        .map { patient ->
          patient.identifiers().single { it.startsWith("$HOSPITAL_NUMBER_SYSTEM|") }
        }
        .map { it.substringAfter('|') }
        .sorted(),
    )
  }

  @Test
  fun aGroupNotSetUpIsRefusedBeforeAnythingIsDeleted() = runTest {
    val codelab = Codelab()
    codelab.reset.run(today)
    codelab.groups.add(1, today)
    codelab.groups.seed(CodelabGroup(2), today)
    val hapiBefore = codelab.hapi.stored.toMap()
    val medplumBefore = codelab.medplum.stored.toMap()

    listOf(2, 9).forEach { number ->
      val failure =
        assertFailsWith<UsageError> { codelab.reset.run(today, group = CodelabGroup(number)) }
      assertEquals("Group $number is not set up — run `trust-demo groups add`", failure.message)
    }
    assertEquals(hapiBefore, codelab.hapi.stored)
    assertEquals(medplumBefore, codelab.medplum.stored)
  }

  @Test
  fun aFullResetThatCannotReachKeycloakRefusesWhileGroupsExist() = runTest {
    val codelab = Codelab()
    codelab.reset.run(today)
    codelab.groups.add(1, today)
    val hapiBefore = codelab.hapi.stored.toMap()
    val medplumBefore = codelab.medplum.stored.toMap()
    val withoutKeycloak =
      Reset(
        codelab.hapi.server,
        codelab.medplum.admin,
        "pw",
        createTempDirectory(),
        WATCH_PORT,
        CLIENT_ORIGIN,
      )

    val failure = assertFailsWith<CliktError> { withoutKeycloak.run(today) }

    assertTrue("TRUSTDEMO_CLI_CLIENT_SECRET" in failure.message.orEmpty(), failure.message)
    assertEquals(hapiBefore, codelab.hapi.stored)
    assertEquals(medplumBefore, codelab.medplum.stored)
  }

  @Test
  fun aDeleteHapiRefusesStopsTheGroupResetBeforeItReseeds() = runTest {
    val two = CodelabGroup(2)
    val codelab = Codelab()
    codelab.reset.run(today)
    codelab.groups.add(2, today)
    codelab.registerHousehold(two)
    val child = "Patient/${two.id("Noy")}"
    codelab.hapi.refusedDeletes += child
    val medplumBefore = codelab.medplum.stored.toMap()

    val failure = assertFailsWith<CliktError> { codelab.reset.run(today, group = two) }

    assertTrue(child in failure.message.orEmpty(), failure.message)
    assertTrue(child in codelab.hapi.stored)
    assertEquals(medplumBefore, codelab.medplum.stored)
  }

  private suspend fun resetInto(medplum: FakeMedplum, beforeJ1: Boolean = false): FakeMedplum {
    Reset(
        FakeHapi().server,
        medplum.admin,
        "password",
        createTempDirectory(),
        WATCH_PORT,
        CLIENT_ORIGIN,
      )
      .run(today, beforeJ1)
    return medplum
  }

  private suspend fun stateOf(medplum: FakeMedplum, resetDay: LocalDate): StoryState {
    val patients = medplum.admin.searchResources("Patient", mapOf("identifier" to HOSPITAL_NUMBER))
    val doses = medplum.admin.searchResources("Immunization", emptyMap())
    val labels = expectations.getValue(Step.J1).map { it.label }
    return StoryState(resetDay, resetDay, mapOf(labels[0] to patients, labels[1] to doses))
  }

  private fun JsonObject.profile() =
    getValue("meta").jsonObject.getValue("profile").jsonArray.single().jsonPrimitive.content
}
