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

import dev.ohs.fhir.model.r4.Immunization
import java.time.Clock
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

private val records: JsonObject =
  Json.parseToJsonElement(
      checkNotNull(StoryState::class.java.getResource("/move/story-records.json")).readText()
    )
    .jsonObject

private fun JsonObject.records(name: String) = getValue(name).jsonArray.map { it.jsonObject }

private suspend fun FakeMedplum.seed(records: List<JsonObject>, group: CodelabGroup?) {
  admin.searchJson("Patient", emptyMap())
  val project = stored.keys.single { it.startsWith("Project/") }.substringAfter('/')
  val accounts = admin.accounts(group).map { buildJsonObject { put("reference", it) } }
  records.forEach {
    stored["${it.text("resourceType")}/${it.text("id")}"] =
      JsonObject(
        it +
          ("meta" to
            JsonObject(
              mapOf("project" to JsonPrimitive(project), "accounts" to JsonArray(accounts))
            ))
      )
  }
}

private val linkField =
  mapOf("QuestionnaireResponse" to "subject", "List" to "subject", "Task" to "for")

private fun JsonElement.renamed(group: CodelabGroup, ids: Set<String>): JsonElement =
  when (this) {
    is JsonObject ->
      JsonObject(
        mapValues { (key, value) ->
          val text = (value as? JsonPrimitive)?.content.orEmpty()
          when {
            key == "id" && text in ids -> JsonPrimitive(group.id(text))
            key == "reference" && text.substringAfter('/') in ids ->
              JsonPrimitive("${text.substringBefore('/')}/${group.id(text.substringAfter('/'))}")
            key == "given" && value is JsonArray ->
              JsonArray(value.map { JsonPrimitive(group.named((it as JsonPrimitive).content)) })
            else -> value.renamed(group, ids)
          }
        }
      )
    is JsonArray -> JsonArray(map { it.renamed(group, ids) })
    else -> this
  }

/** [record] as one group's copy (or the default demo's), at that scope's facility and Somsak. */
private fun placed(record: JsonObject, group: CodelabGroup?, ids: Set<String>): JsonObject {
  val copy = group?.let { record.renamed(it, ids) as JsonObject } ?: record
  val scope = group?.let(Scope::of) ?: Scope.default()
  val somsak = buildJsonObject { put("reference", "Patient/${group?.id("Somsak") ?: "Somsak"}") }
  val type = copy.text("resourceType")
  val field = linkField[type] ?: "patient"
  return when {
    type == "Patient" ->
      JsonObject(
        copy + ("managingOrganization" to buildJsonObject { put("reference", scope.facility) })
      )
    type == "Group" -> copy
    type == "Bundle" ->
      JsonObject(
        copy +
          ("entry" to
            JsonArray(
              listOf(
                buildJsonObject {
                  put(
                    "resource",
                    buildJsonObject {
                      put("resourceType", "Composition")
                      put("status", "final")
                      put("date", "2026-10-26T09:00:00Z")
                      put("title", "Summary")
                      put(
                        "type",
                        buildJsonObject {
                          put(
                            "coding",
                            JsonArray(listOf(buildJsonObject { put("code", "60591-5") })),
                          )
                        },
                      )
                      put("author", JsonArray(listOf(buildJsonObject { put("display", "Anan") })))
                      put("subject", somsak)
                    },
                  )
                }
              )
            ))
      )
    type == "Provenance" ->
      JsonObject(copy + ("target" to JsonArray(copy.getValue("target").jsonArray + somsak)))
    field in copy -> copy
    else -> JsonObject(copy + (field to somsak))
  }
}

private data class World(val hapi: FakeStoryHapi, val medplum: FakeMedplum, val move: TimeMove)

private const val EXPLICIT_CONSENT =
  "http://smart.who.int/trust-phw/StructureDefinition/PHWExplicitConsent"

private val share = buildJsonObject {
  put("resourceType", "Consent")
  put("id", "Share")
  put("status", "active")
  put("scope", buildJsonObject { put("text", "patient-privacy") })
  put("category", JsonArray(listOf(buildJsonObject { put("text", "59284-0") })))
  put(
    "meta",
    buildJsonObject { put("profile", JsonArray(listOf(JsonPrimitive(EXPLICIT_CONSENT)))) },
  )
}

private val now = Clock.fixed(Instant.parse("2026-11-13T02:59:00Z"), ZoneOffset.ofHours(7))

private suspend fun world(
  state: StoryState,
  extra: List<JsonObject> = emptyList(),
  cast: List<CodelabGroup?> = listOf(null),
  moving: CodelabGroup? = null,
  extraIn: CodelabGroup? = moving,
): World {
  val ids =
    (records.records("hapi") + records.records("medplum")).mapNotNull { it.text("id") }.toSet()
  val hapi =
    FakeStoryHapi(
      cast.flatMap { group ->
        (records.records("hapi") + extra.takeIf { group == extraIn }.orEmpty()).map {
          placed(it, group, ids)
        }
      }
    )
  val medplum =
    FakeMedplum().also { fake ->
      fake.admin.seedBase(ig)
      cast.filterNotNull().forEach { fake.admin.seedBase(ig, it) }
      cast.forEach { group ->
        fake.seed(records.records("medplum").map { placed(it, group, ids) }, group)
      }
    }
  val scope = moving?.let(Scope::of) ?: Scope.default()
  return World(hapi, medplum, TimeMove({ state }, hapi.server, medplum.admin, now, scope))
}

private fun Immunization.occurrenceDate(): String = fields().text("occurrenceDateTime")!!

class TimeMoveTest {
  @Test
  fun moveIsRefusedBeforeJ3IsComplete() = runTest {
    assertFailsWith<MoveRefused> {
      world(fixtureState("steps/mid-J3B.json")).move.plan(withYearDoses = true)
    }
    assertFailsWith<MoveRefused> {
      world(fixtureState("steps/after-move.json")).move.plan(withYearDoses = false)
    }
    val partial = buildJsonObject {
      put("resourceType", "Patient")
      put("id", "Partial")
      put("birthDate", "2026-10")
    }
    assertFailsWith<MoveRefused> {
      world(fixtureState("steps/before-YEAR.json"), listOf(partial)).move.plan(false)
    }
  }

  @Test
  fun moveShiftsEveryStoryDateByMinus293AndKeepsEveryGap() = runTest {
    val (hapi, medplum, move) = world(fixtureState("steps/before-YEAR.json"))
    val plan = move.plan(withYearDoses = false)
    assertEquals(-293, plan.shiftDays)
    assertTrue(plan.changes.all { ChronoUnit.DAYS.between(it.from, it.to) == -293L })
    assertTrue(plan.changes.none { it.path.startsWith("meta") })
    assertEquals(
      StoryDates.paths.keys,
      plan.changes.map { it.reference.substringBefore('/') }.toSet(),
    )
    assertEquals(Server.entries.toSet(), plan.changes.map { it.server }.toSet())
    assertTrue(
      plan.changes.none { it.reference.contains("TrustDemo") && !it.reference.startsWith("Group") }
    )
    assertTrue(plan.changes.any { it.path == "item[0].item[0].answer[0].valueDate" })
    assertTrue(
      plan.changes.any { it.path == "item[0].item[0].answer[0].item[0].answer[0].valueDate" }
    )
    move.apply(plan)
    assertEquals("2026-01-25T07:30:00Z", hapi.stored.getValue("List/Share").text("date"))
    assertEquals(
      "2026-01-25T07:30:00Z",
      hapi.stored.getValue("DocumentReference/ShareBundle").text("date"),
    )
    assertEquals("2025-11-16", hapi.stored.getValue("Patient/Somsak").text("birthDate"))
    assertEquals("2025-11-16", medplum.stored.getValue("Patient/TaifafekiSomsak").text("birthDate"))
    assertEquals(
      "2026-11-14T07:00:00Z",
      medplum.stored.getValue("DocumentReference/Card").text("date"),
    )
    val half = world(fixtureState("steps/half-moved.json")).move.plan(withYearDoses = false)
    assertEquals(setOf(Server.HAPI), half.changes.map { it.server }.toSet())
  }

  @Test
  fun moveIsRefusedWhileSharesExist() = runTest {
    val refused =
      assertFailsWith<MoveRefused> {
        world(fixtureState("steps/before-YEAR.json"), listOf(share)).move.plan(false)
      }
    assertTrue("withdraw the shares or reset first" in refused.message!!)
  }

  @Test
  fun yearDosesLandOnTheIgDatesUnderTheNewAnchor() = runTest {
    val (hapi, _, move) = world(fixtureState("steps/before-YEAR-day-before.json"))
    val plan = move.plan(withYearDoses = true)
    val doses = plan.yearDoses
    val before = hapi.stored.size
    move.apply(plan)
    assertEquals(before + 4, hapi.stored.size)
    assertEquals(
      listOf("2026-01-24", "2026-01-24", "2026-01-24", "2026-08-15"),
      doses.map { it.occurrenceDate() },
    )
  }

  @Test
  fun yearDosesCompleteTheVisitTheyFulfil() = runTest {
    val booked =
      Json.parseToJsonElement(
          """{"resourceType":"ImmunizationRecommendation","id":"Booked","date":"2026-12-16",
          "patient":{"reference":"Patient/Somsak"},"recommendation":[""" +
            listOf("PENTA-1", "OPV-1", "PCV-1").joinToString(",") {
              """{"vaccineCode":[{"coding":[{"code":"XXU-EPI-$it"}]}],
              "forecastStatus":{"coding":[{"code":"due"}]}}"""
            } +
            "]}"
        )
        .jsonObject
    val reminder =
      Json.parseToJsonElement(
          """{"resourceType":"Task","id":"BookedReminder","status":"requested","intent":"plan",
          "focus":{"reference":"ImmunizationRecommendation/Booked"}}"""
        )
        .jsonObject
    val (hapi, _, move) =
      world(fixtureState("steps/before-YEAR-day-before.json"), listOf(booked, reminder))

    val plan = move.plan(withYearDoses = true)
    assertEquals(listOf("ImmunizationRecommendation/Booked", "Task/BookedReminder"), plan.fulfilled)
    move.apply(plan)

    val visit = hapi.stored.getValue("ImmunizationRecommendation/Booked")
    assertEquals("2026-02-26", visit.text("date"))
    assertEquals(
      List(3) { "complete" },
      visit.getValue("recommendation").jsonArray.map {
        it.jsonObject
          .getValue("forecastStatus")
          .jsonObject
          .getValue("coding")
          .jsonArray
          .single()
          .jsonObject
          .text("code")
      },
    )
    assertEquals("completed", hapi.stored.getValue("Task/BookedReminder").text("status"))
    assertEquals("requested", hapi.stored.getValue("Task/Reminder").text("status"))
  }

  @Test
  fun aGroupsMoveShiftsOnlyItsDates() = runTest {
    val one = CodelabGroup(1)
    val (hapi, medplum, move) =
      world(
        fixtureState("steps/before-YEAR.json"),
        cast = listOf(null, one, CodelabGroup(2)),
        moving = one,
      )
    val hapiBefore = hapi.stored.toMap()
    val medplumBefore = medplum.stored.toMap()

    val plan = move.plan(withYearDoses = true)
    assertTrue(plan.changes.isNotEmpty() && plan.changes.all { it.reference.endsWith("-g1") })
    assertTrue("Move group 1 J3 to J4.0" in plan.describe())
    move.apply(plan)

    val own = { key: String -> key.endsWith("-g1") }
    assertEquals(hapiBefore.size + 4, hapi.stored.size)
    assertEquals(
      hapiBefore.filterKeys { !own(it) },
      hapi.stored.filterKeys { it in hapiBefore && !own(it) },
    )
    assertEquals(medplumBefore.filterKeys { !own(it) }, medplum.stored.filterKeys { !own(it) })
    assertEquals("2025-11-16", hapi.stored.getValue("Patient/Somsak-g1").text("birthDate"))
    assertEquals(
      "2025-11-16",
      medplum.stored.getValue("Patient/TaifafekiSomsak-g1").text("birthDate"),
    )
    assertEquals(
      List(4) { "Patient/Somsak-g1" },
      plan.yearDoses.map { it.fields().getValue("patient").jsonObject.text("reference") },
    )
  }

  @Test
  fun aSummaryBundleMovesWithItsPatientsGroupOnly() = runTest {
    val two = CodelabGroup(2)
    val state = fixtureState("steps/before-YEAR.json")
    val cast = listOf(null, CodelabGroup(1), two)
    suspend fun bundles(moving: CodelabGroup?) =
      world(state, cast = cast, moving = moving)
        .move
        .plan(false)
        .changes
        .map { it.reference }
        .filter { it.startsWith("Bundle/") }

    assertEquals(listOf("Bundle/Ips-g2"), bundles(two))
    assertEquals(listOf("Bundle/Ips-g1"), bundles(CodelabGroup(1)))
    assertEquals(listOf("Bundle/Ips"), bundles(null))
  }

  @Test
  fun theDefaultMoveLeavesGroupsAlone() = runTest {
    val (hapi, medplum, move) =
      world(
        fixtureState("steps/before-YEAR.json"),
        cast = listOf(null, CodelabGroup(1), CodelabGroup(2)),
      )
    val hapiBefore = hapi.stored.toMap()
    val medplumBefore = medplum.stored.toMap()

    val plan = move.plan(withYearDoses = true)
    assertTrue(plan.changes.isNotEmpty() && plan.changes.none { "-g" in it.reference })
    move.apply(plan)

    val grouped = { key: String -> "-g" in key }
    assertEquals(hapiBefore.filterKeys(grouped), hapi.stored.filterKeys(grouped))
    assertEquals(medplumBefore.filterKeys(grouped), medplum.stored.filterKeys(grouped))
    assertEquals("2025-11-16", hapi.stored.getValue("Patient/Somsak").text("birthDate"))
    assertEquals(
      List(4) { "Patient/Somsak" },
      plan.yearDoses.map { it.fields().getValue("patient").jsonObject.text("reference") },
    )
  }

  @Test
  fun anotherGroupsShareDoesNotRefuseTheMove() = runTest {
    val one = CodelabGroup(1)
    val two = CodelabGroup(2)
    val state = fixtureState("steps/before-YEAR.json")
    val cast = listOf(null, one, two)
    world(state, listOf(share), cast, moving = one, extraIn = two).move.plan(false)
    assertFailsWith<MoveRefused> {
      world(state, listOf(share), cast, moving = one, extraIn = one).move.plan(false)
    }
  }

  @Test
  fun onlyAStoryWaitingAtTheYearStepMovesByItself() = runTest {
    val one = CodelabGroup(1)
    val two = CodelabGroup(2)
    val three = CodelabGroup(3)
    val four = CodelabGroup(4)
    val stories = listOf(null, one, two, three, four)
    val (hapi, medplum, _) = world(fixtureState("steps/before-YEAR.json"), cast = stories)
    val states =
      mapOf(
        null to fixtureState("steps/before-YEAR.json"),
        one to fixtureState("steps/before-YEAR.json"),
        two to fixtureState("steps/before-J2.json"),
        three to fixtureState("steps/mid-J3B.json"),
        four to fixtureState("steps/after-move.json"),
      )
    val before = hapi.stored.size
    val said =
      ReadyMoves(
          hapi.server,
          medplum.admin,
          { group -> StoryStates { states.getValue(group) } },
          now,
        )
        .move(stories)
    assertEquals(
      listOf("Default demo", "Group 1"),
      said.map { it.substringBefore(": moved to J4.0") },
    )
    assertEquals(before + 8, hapi.stored.size)
    listOf("Patient/Somsak", "Patient/${one.id("Somsak")}").forEach {
      assertEquals("2025-11-16", hapi.stored.getValue(it).text("birthDate"))
    }
    listOf("Patient/TaifafekiSomsak", "Patient/${one.id("TaifafekiSomsak")}").forEach {
      assertEquals("2025-11-16", medplum.stored.getValue(it).text("birthDate"))
    }
    listOf(two, three, four).forEach {
      assertEquals(
        "2026-09-05",
        hapi.stored.getValue("Patient/${it.id("Somsak")}").text("birthDate"),
      )
    }
  }

  @Test
  fun aRefusedGroupLeavesTheNextGroupMoving() = runTest {
    val one = CodelabGroup(1)
    val two = CodelabGroup(2)
    val state = fixtureState("steps/before-YEAR.json")
    val (hapi, medplum, _) = world(state, listOf(share), listOf(one, two), extraIn = one)
    val said =
      ReadyMoves(hapi.server, medplum.admin, { StoryStates { state } }, now).move(listOf(one, two))
    assertTrue("withdraw the shares or reset first" in said.first())
    assertTrue(said.last().startsWith("Group 2: moved to J4.0"))
    assertEquals(
      "2026-09-05",
      hapi.stored.getValue("Patient/${one.id("Somsak")}").text("birthDate"),
    )
    assertEquals(
      "2025-11-16",
      hapi.stored.getValue("Patient/${two.id("Somsak")}").text("birthDate"),
    )
  }

  @Test
  fun expireConsentsEndsActiveConsentsOneMinuteBeforeNow() = runTest {
    val (hapi, _, move) = world(fixtureState("steps/before-J41.json"))
    val before = hapi.stored.toMap()
    move.expireConsents()
    val end = "2026-11-13T09:58:00+07:00"
    listOf("ActiveConsent", "TodayConsent").forEach {
      val consent = hapi.stored.getValue("Consent/$it")
      assertEquals(end, consent.provisionPeriod().text("end"))
      assertTrue(
        OffsetDateTime.parse(consent.provisionPeriod().text("start")!!) <= OffsetDateTime.parse(end)
      )
      assertEquals(before.getValue("Consent/$it").withoutEnd(), consent.withoutEnd())
    }
    assertEquals(before.getValue("Consent/RejectedConsent"), hapi.stored["Consent/RejectedConsent"])
  }
}

private fun JsonObject.provisionPeriod() =
  getValue("provision").jsonObject.getValue("period").jsonObject

private fun JsonObject.withoutEnd() =
  JsonObject(
    this +
      ("provision" to
        JsonObject(
          getValue("provision").jsonObject + ("period" to JsonObject(provisionPeriod() - "end"))
        ))
  )
