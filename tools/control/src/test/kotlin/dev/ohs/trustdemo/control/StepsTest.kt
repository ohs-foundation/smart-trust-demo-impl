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

import com.github.ajalt.clikt.core.UsageError
import dev.ohs.fhir.model.r4.Immunization
import dev.ohs.fhir.model.r4.Patient
import dev.ohs.trustdemo.trustkit.CardSigner
import dev.ohs.trustdemo.trustkit.StoryClock
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

class StepsTest {
  @Test
  fun statusNamesTheStepFromItsFixture() {
    Step.entries.forEach { step ->
      assertEquals(
        step,
        StepEngine.currentStep(fixtureState("steps/before-${step.name}.json")),
        "$step",
      )
    }
    val partial = fixtureState("steps/j1-partial.json")
    assertEquals(Step.J1, StepEngine.currentStep(partial))
    assertEquals("in progress", statusLine(partial, Step.J1))
    val skipped = fixtureState("steps/j2-without-J1.json")
    assertEquals(Step.J1, StepEngine.currentStep(skipped))
    assertContains(status(skipped), "! J1 incomplete although J2 records exist")
  }

  @Test
  fun allStepsDoneGivesNoCurrentStep() =
    listOf("after-J41", "after-move").forEach {
      assertNull(StepEngine.currentStep(fixtureState("steps/$it.json")), it)
    }

  @Test
  fun j2ShowsAsNotYetSyncedWhenOnlyJ1IsOnTheServers() =
    assertEquals(
      "in progress or not yet synced",
      statusLine(fixtureState("steps/before-J2.json"), Step.J2),
    )

  @Test
  fun inspectListsMetAndMissingRecordsForTheCurrentStep() {
    val out = inspect(fixtureState("steps/mid-J3B.json"))
    assertContains(out, "J3b · A foreign record used for the next vaccine · 1 of 4 written")
    assertContains(out, "status active, expected completed")
  }

  @Test
  fun theStoryAnchorsAreTheIgsDates() {
    fun dateOf(id: String, vararg path: String): String? {
      val record = ig.single { it.id == id }.fields()
      return path
        .dropLast(1)
        .fold(record) { node, name -> node.getValue(name).jsonObject }
        .text(path.last())
        ?.take(10)
    }
    assertEquals(IG_BIRTH.toString(), dateOf("TrustDemoSomsak", "birthDate"))
    assertEquals(IG_J3.toString(), dateOf("TrustDemoJ3Verification", "recorded"))
    assertEquals(IG_J40.toString(), dateOf("TrustDemoJ4Consent", "provision", "period", "start"))
  }

  @Test
  fun resetDayComesFromTheIssuedCardNotItsUploadTime() = runTest {
    val resetDay = LocalDate.parse("2026-11-14")
    val medplum = FakeMedplum()
    val somsak = ig.filterIsInstance<Patient>().single { it.id == "TrustDemoTaifafekiSomsak" }
    val dose = ig.filterIsInstance<Immunization>().single { it.id == "TrustDemoJ1HepB" }
    val hc1 = CardSigner.sign(dose, somsak, StoryClock(IG_J3, resetDay))
    medplum.admin.seedBase(ig)
    medplum.stored["DocumentReference/card"] = buildJsonObject {
      put("resourceType", "DocumentReference")
      put("id", "card")
      put("status", "current")
      val hospital = medplum.stored.values.first { it.igId() == "TrustDemoKesaroHospital" }
      put(
        "meta",
        JsonObject(
          hospital.getValue("meta").jsonObject +
            mapOf(
              "lastUpdated" to JsonPrimitive("2026-11-17T09:00:00Z"),
              "accounts" to buildJsonArray { add(reference("Organization/${hospital.text("id")}")) },
            )
        ),
      )
      put(
        "identifier",
        buildJsonArray {
          add(
            buildJsonObject {
              put("system", "http://smart.who.int/trust-demo/sid/xxr-kesaro-hn")
              put("value", "CRH-HN-68-104377")
            }
          )
        },
      )
      put(
        "content",
        buildJsonArray {
          add(
            buildJsonObject {
              put(
                "attachment",
                buildJsonObject {
                  put("data", Base64.getEncoder().encodeToString(hc1.toByteArray()))
                },
              )
            }
          )
        },
      )
    }
    val engine =
      StepEngine(
        FhirServer("http://hapi.test/fhir", { null }, emptyHapi),
        medplum.admin,
        Clock.fixed(Instant.parse("2026-11-20T08:00:00Z"), ZoneOffset.UTC),
      )
    assertEquals(resetDay, engine.state().resetDay)
  }

  @Test
  fun aParticipantsSomsakInAnotherGroupIsNotFollowed() = runTest {
    val medplum = kesaro(CodelabGroup(1), CodelabGroup(2))
    suspend fun j2(facility: String, group: CodelabGroup? = null): Int {
      val participant = registered("Participant", "Somsak", facility, Dates(TODAY).birthDate)
      return stateOf(FakeStoryHapi(participant), medplum, group).metCount(Step.J2)
    }

    assertEquals(5, j2(LOMARU))
    assertEquals(0, j2("$LOMARU-g2"))
    assertEquals(0, j2("$LOMARU-g2", CodelabGroup(1)))
  }

  @Test
  fun aGroupFollowsItsOwnSomsak() = runTest {
    val group = CodelabGroup(2)
    val resetDay = LocalDate.parse("2026-11-14")
    val medplum = kesaro(group)
    medplum.admin.seedJ1(ig, ChronoUnit.DAYS.between(IG_J3, LocalDate.parse("2026-11-10")))
    medplum.admin.seedJ1(ig, ChronoUnit.DAYS.between(IG_J3, resetDay), group)
    medplum.receipt("TrustDemoKesaroClinic")
    val receipt = medplum.receipt("TrustDemoKesaroClinic-g2", about = "Two-consent")
    medplum.receipt("TrustDemoKesaroClinic-g2", about = "Twenty-consent")
    val born = Dates(resetDay, moved = true).birthDate
    val hapi =
      FakeStoryHapi(
        registered("Default", "Somsak", LOMARU, born) +
          registered("Two", "Somsak2", "$LOMARU-g2", born) +
          registered("Twenty", "Somsak20", "$LOMARU-g20", born) +
          listOf(consent("Two"), consent("Twenty"))
      )

    val state = stateOf(hapi, medplum, group)

    assertEquals(Newborn.somsak(group), state.newborn)
    assertEquals(resetDay, state.resetDay)
    assertTrue(state.movedOnOnesa)
    assertEquals(5, state.metCount(Step.J2))
    val j2 = state.expectations.getValue(Step.J2).flatMap(state::recordsFor)
    assertEquals(setOf("Two"), j2.map { it.id!!.substringBefore('-') }.toSet())
    val patient = state.recordsFor(state.expectations.getValue(Step.J1).first()).single()
    assertTrue(medplum.stored.getValue(patient.ref()).hasIdentifier(group.hospitalNumber))
    val receipts = state.recordsFor(state.expectations.getValue(Step.J41).last())
    assertEquals(listOf(receipt), receipts.map { it.ref() })
  }

  @Test
  fun aHospitalNumberReusedInAGroupIsNotRead() = runTest {
    val group = CodelabGroup(2)
    val resetDay = LocalDate.parse("2026-11-14")
    val medplum = kesaro(group)
    medplum.admin.seedJ1(ig, ChronoUnit.DAYS.between(IG_J3, LocalDate.parse("2026-11-10")), group)
    medplum.retyped(group.hospitalNumber, Newborn.SOMSAK.hospitalNumber)
    medplum.admin.seedJ1(ig, ChronoUnit.DAYS.between(IG_J3, resetDay))

    val state = stateOf(FakeStoryHapi(), medplum)

    assertEquals(resetDay, state.resetDay)
    assertEquals(1, state.recordsFor(state.expectations.getValue(Step.J1).first()).size)
  }

  @Test
  fun aGroupsOtherChildIsNotCountedForItsSomsak() = runTest {
    val group = CodelabGroup(2)
    val medplum = kesaro(group)
    val noy = registered("Noy", "Noy2", "$LOMARU-g2", TODAY)
    val fenced =
      listOf(
        "Registration questionnaire response",
        "Verification provenance",
        "Access audit event, released",
      )
    suspend fun met(vararg children: Pair<String, String>): List<Boolean> {
      val records =
        children.flatMap { (id, given) ->
          registered(id, given, "$LOMARU-g2", TODAY) + verified(id) + accessed(id)
        }
      val state = stateOf(FakeStoryHapi(records), medplum, group)
      return fenced.map { label ->
        state.isMet(state.expectations.values.flatten().single { it.label == label })
      }
    }

    assertEquals(0, stateOf(FakeStoryHapi(noy), medplum, group).metCount(Step.J2))
    assertEquals(listOf(false, false, false), met("Noy" to "Noy2"))
    assertEquals(listOf(true, true, true), met("Noy" to "Noy2", "Two" to "Somsak2"))
  }

  @Test
  fun hepBCodedForTheScheduleMeetsJ3b() = runTest {
    val epi = ig.single { it.id == "TrustDemoOnesaEpiSchedule" }.fields().text("url")!!
    val medplum = kesaro()
    val children =
      registered("Default", "Somsak", LOMARU, TODAY).take(1) +
        registered("Participant", "Somsak", "$LOMARU-g2", TODAY).take(1)
    suspend fun met(vararg doses: JsonObject): Boolean {
      val state = stateOf(FakeStoryHapi(children + doses), medplum)
      return state.isMet(
        state.expectations.getValue(Step.J3B).single {
          it.label == "Hep B dose carries its schedule code"
        }
      )
    }

    assertEquals(4, expectations.getValue(Step.J3B).size)
    assertFalse(
      met(dose("HepB", "Default", HEPB), dose("Bcg", "Default", BCG, epi to "XXU-EPI-BCG"))
    )
    assertFalse(met(dose("Theirs", "Participant", HEPB, epi to "XXU-EPI-HEPB-BD")))
    assertTrue(met(dose("HepB", "Default", HEPB, epi to "XXU-EPI-HEPB-BD")))
  }

  @Test
  fun aGroupsStatusNamesItsLoginsAndCards() {
    val group = CodelabGroup(2)
    val fixture = fixtureState("steps/before-J2.json")
    val found = fixture.found.mapKeys { it.key.replace("Somsak's", "Somsak2's") }
    val state =
      StoryState(fixture.today, fixture.resetDay, found, Newborn.somsak(group), Scope.of(group))

    assertEquals(Step.J2, StepEngine.currentStep(state))
    assertContains(currentStep(state), "(trust-demo qr <card> --group 2)")
    assertContains(status(state), "Keycloak: vilay2, chanthason2, bounmy2, khamla2\n")
    assertContains(status(state), "Medplum:  anan2@kesaro.example")
  }

  @Test
  fun aGroupNotSetUpIsExplained() = runTest {
    val failure =
      assertFailsWith<UsageError> { stateOf(FakeStoryHapi(), kesaro(), CodelabGroup(9)) }

    assertEquals("Group 9 is not set up — run `trust-demo groups add`", failure.message)
  }

  @Test
  fun theDefaultOnANeverResetStackIsNotStarted() = runTest {
    val state = stateOf(FakeStoryHapi(), FakeMedplum())

    assertEquals(Step.J1, StepEngine.currentStep(state))
    assertEquals("not started", statusLine(state, Step.J1))
  }

  @Test
  fun theFakeHapiHonoursEveryScopeParam() = runTest {
    val records =
      listOf("Default" to LOMARU, "Two" to "$LOMARU-g2").flatMap { (id, facility) ->
        registered(id, "Somsak", facility, TODAY) +
          buildJsonObject {
            put("resourceType", "Group")
            put("id", "$id-household")
            put("type", "person")
            put("actual", true)
            putJsonArray("member") { addJsonObject { put("entity", reference("Patient/$id")) } }
          }
      }
    val hapi = FakeStoryHapi(records).server
    val scope = Scope.of(CodelabGroup(2))

    listOf("Patient", "Immunization", "QuestionnaireResponse", "Group").forEach { type ->
      val found = hapi.search(type, scope.onesaParams(type))
      assertEquals(setOf("Two"), found.map { it.id!!.substringBefore('-') }.toSet(), type)
    }
    assertFails { hapi.search("Patient", mapOf("unknown" to "x")) }
  }
}

private val emptyHapi = MockEngine {
  respond(
    """{"resourceType":"Bundle","type":"searchset"}""",
    headers = headersOf(HttpHeaders.ContentType, "application/fhir+json"),
  )
}

private val TODAY = LocalDate.parse("2026-11-20")
private const val LOMARU = "Organization/TrustDemoLomaruDhc"
private const val PREQUAL = "http://smart.who.int/pcmt-vaxprequal/CodeSystem/PreQualProductIds"
private const val HEPB = "a3K3X000006MiiXUAS"
private const val BCG = "a3K3X000006MiisUAC"
private const val DESIGN = "http://smart.who.int/trust-demo/StructureDefinition"

private suspend fun kesaro(vararg groups: CodelabGroup) =
  FakeMedplum().apply {
    admin.seedBase(ig)
    groups.forEach { admin.seedBase(ig, it) }
  }

private suspend fun stateOf(
  hapi: FakeStoryHapi,
  medplum: FakeMedplum,
  group: CodelabGroup? = null,
) =
  StepEngine(
      hapi.server,
      medplum.admin,
      Clock.fixed(Instant.parse("${TODAY}T08:00:00Z"), ZoneOffset.UTC),
      Newborn.somsak(group).hospitalNumber,
      group?.let(Scope::of) ?: Scope.default(),
    )
    .state()

private fun reference(target: String) = buildJsonObject { put("reference", target) }

private fun coded(vararg codings: Pair<String, String>) = buildJsonObject {
  putJsonArray("coding") {
    codings.forEach { (system, code) ->
      addJsonObject {
        put("system", system)
        put("code", code)
      }
    }
  }
}

/** A Sengmany child [given] at [facility] with the records a CHW writes in J2. */
private fun registered(id: String, given: String, facility: String, born: LocalDate) =
  listOf(
    buildJsonObject {
      put("resourceType", "Patient")
      put("id", id)
      putJsonArray("name") {
        addJsonObject {
          put("family", "Sengmany")
          putJsonArray("given") { add(given) }
        }
      }
      put("managingOrganization", reference(facility))
      put("birthDate", born.toString())
    },
    record("QuestionnaireResponse", "$id-registration") {
      put("status", "completed")
      put(
        "questionnaire",
        "http://ohs.dev/fhir/trust-demo/Questionnaire/TrustDemoHouseholdRegistration",
      )
      put("subject", reference("Patient/$id"))
    },
    parent(id, "MTH"),
    parent(id, "FTH"),
    dose("$id-hepb", id, HEPB),
    dose("$id-bcg", id, BCG),
    record("ServiceRequest", "$id-referral") {
      put("status", "active")
      put("intent", "order")
      put("subject", reference("Patient/$id"))
      put("code", coded("http://snomed.info/sct" to "3457005"))
    },
  )

private fun record(type: String, id: String, fields: JsonObjectBuilder.() -> Unit) =
  buildJsonObject {
    put("resourceType", type)
    put("id", id)
    fields()
  }

private fun parent(child: String, role: String) =
  record("RelatedPerson", "$child-$role") {
    put("patient", reference("Patient/$child"))
    putJsonArray("relationship") {
      add(coded("http://terminology.hl7.org/CodeSystem/v3-RoleCode" to role))
    }
  }

/** The verification Provenance the app writes for [child]'s Hep B dose, naming the child too. */
private fun verified(child: String) =
  record("Provenance", "$child-verification") {
    putJsonObject("meta") {
      putJsonArray("profile") { add("$DESIGN/TrustDemoOnesaDvcVerification") }
    }
    putJsonArray("target") {
      addJsonObject { put("reference", "Immunization/$child-hepb") }
      addJsonObject { put("reference", "Patient/$child") }
    }
    put("recorded", "${TODAY}T09:00:00Z")
    putJsonArray("agent") { addJsonObject { put("who", reference("Practitioner/nurse")) } }
  }

/** The VHL service's released access to [child]'s summary. */
private fun accessed(child: String) =
  record("AuditEvent", "$child-access") {
    putJsonObject("meta") { putJsonArray("profile") { add("$DESIGN/TrustDemoOnesaVhlAccess") } }
    put("type", buildJsonObject { put("code", "rest") })
    put("recorded", "${TODAY}T10:00:00Z")
    put("outcome", "0")
    putJsonArray("agent") { addJsonObject { put("requestor", false) } }
    put("source", buildJsonObject { put("observer", reference("Device/vhl")) })
    putJsonArray("entity") { addJsonObject { put("what", reference("Patient/$child")) } }
  }

private fun dose(
  id: String,
  child: String,
  product: String,
  schedule: Pair<String, String>? = null,
) =
  record("Immunization", id) {
    put("status", "completed")
    put("primarySource", false)
    put("occurrenceDateTime", "2026-09-05")
    put("patient", reference("Patient/$child"))
    put("vaccineCode", coded(*listOfNotNull(PREQUAL to product, schedule).toTypedArray()))
  }

/** [child]'s consent to share their summary. */
private fun consent(child: String) =
  record("Consent", "$child-consent") {
    putJsonObject("meta") {
      putJsonArray("profile") {
        add("http://smart.who.int/trust-phw/StructureDefinition/PHWExplicitConsent")
      }
    }
    put("status", "active")
    put("scope", coded("http://terminology.hl7.org/CodeSystem/consentscope" to "patient-privacy"))
    putJsonArray("category") { add(coded("http://loinc.org" to "59284-0")) }
    put("patient", reference("Patient/$child"))
  }

/**
 * Files a VHL receipt under the clinic with IG id [clinic], as the facility client does, citing the
 * Onesa consent with id [about] the summary was shared under.
 */
private fun FakeMedplum.receipt(clinic: String, about: String? = null): String {
  val account = stored.entries.single { it.value.igId() == clinic }.key
  val id = listOfNotNull("receipt", clinic, about).joinToString("-")
  stored["Provenance/$id"] = buildJsonObject {
    put("resourceType", "Provenance")
    put("id", id)
    putJsonObject("meta") {
      put("project", stored.getValue(account).getValue("meta").jsonObject.getValue("project"))
      putJsonArray("profile") {
        add("http://smart.who.int/trust-demo/StructureDefinition/TrustDemoTaifafekiVhlReceipt")
      }
      putJsonArray("accounts") { add(reference(account)) }
    }
    put("recorded", "${TODAY}T10:00:00Z")
    putJsonArray("target") { addJsonObject { put("display", "Patient summary from Onesa") } }
    putJsonArray("agent") { addJsonObject { put("who", reference("Practitioner/anan")) } }
    if (about != null) {
      putJsonArray("entity") {
        addJsonObject {
          put("role", "source")
          put("what", reference("http://smart.who.int/trust-demo/Consent/$about"))
        }
      }
    }
  }
  return "Provenance/$id"
}
