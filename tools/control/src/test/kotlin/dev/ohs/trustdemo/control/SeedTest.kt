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

import dev.ohs.fhir.model.r4.ConceptMap
import dev.ohs.fhir.model.r4.Group
import dev.ohs.fhir.model.r4.Location
import dev.ohs.fhir.model.r4.Patient
import dev.ohs.fhir.model.r4.Practitioner
import dev.ohs.fhir.model.r4.RelatedPerson
import java.io.File
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class SeedTest {
  @Test
  fun householdIsSeededWithParentsAndNoManager() {
    val group = Seed.onesaBase(ig).resource<Group>("TrustDemoHousehold")
    assertNull(group.managingEntity)
    assertEquals(
      setOf("Patient/TrustDemoBounmyPatient", "Patient/TrustDemoKhamlaPatient"),
      group.memberRefs(),
    )
  }

  @Test
  fun eachParentLinksToThemselvesAsTheOthersSpouse() {
    listOf(Seed.onesaBase(ig) to "", Seed.groupBase(ig, CodelabGroup(3)) to "-g3").forEach {
      (bundle, suffix) ->
      listOf("Bounmy" to "Khamla", "Khamla" to "Bounmy").forEach { (parent, partner) ->
        val patient = bundle.resource<Patient>("TrustDemo${parent}Patient$suffix")
        val spouse = bundle.resource<RelatedPerson>("TrustDemo${parent}Spouse$suffix")
        assertEquals(
          listOf("RelatedPerson/TrustDemo${parent}Spouse$suffix"),
          patient.link.map { it.other.reference?.value },
        )
        assertEquals("Patient/TrustDemo${partner}Patient$suffix", spouse.patient.reference?.value)
        assertEquals("SPS", spouse.relationship.single().coding.single().code?.value)
        assertEquals("Organization/TrustDemoLomaruDhc$suffix", patient.managingOrganizationRef())
      }
    }
  }

  @Test
  fun conceptMapStartsWithoutHepB() =
    assertNull(
      Seed.onesaBase(ig)
        .resource<ConceptMap>("TrustDemoProductToOnesaEpi")
        .targetFor("a3K3X000006MiiXUAS")
    )

  @Test
  fun noSeededReferencePointsAtAStoryRecord() {
    val bundle = Seed.onesaBase(ig)
    assertTrue(bundle.entry.size > 20)
    val dangling = bundle.allReferences().filterNot { bundle.has(it) }
    assertTrue(dangling.isEmpty(), "references outside the base bundle: $dangling")
  }

  @Test
  fun staffPractitionersCarryTheirKeycloakUserIds() {
    val realm = Json.parseToJsonElement(File(REALM).readText()).jsonObject
    val staff =
      realm
        .getValue("users")
        .jsonArray
        .map { it.jsonObject }
        .filter { fhirUser(it)?.startsWith("Practitioner/") == true }
    assertEquals(
      setOf("vilay", "chanthason"),
      staff.map { it.getValue("username").jsonPrimitive.content }.toSet(),
    )
    val base = Seed.onesaBase(ig)
    staff.forEach { user ->
      val practitioner = base.resource<Practitioner>(fhirUser(user)!!.removePrefix("Practitioner/"))
      val linked = practitioner.identifier.single { it.system?.value == KEYCLOAK_USER_ID }
      assertEquals(
        user.getValue("id").jsonPrimitive.content,
        linked.value?.value,
        user.getValue("username").jsonPrimitive.content,
      )
    }
  }

  @Test
  fun theCliServiceAccountHoldsOnlyWhatFamilyAddNeeds() {
    val realm = Json.parseToJsonElement(File(REALM).readText()).jsonObject
    val client =
      realm
        .getValue("clients")
        .jsonArray
        .map { it.jsonObject }
        .single { it.getValue("clientId").jsonPrimitive.content == "trust-demo-cli" }
    assertEquals("true", client.getValue("serviceAccountsEnabled").jsonPrimitive.content)
    val account =
      realm
        .getValue("users")
        .jsonArray
        .map { it.jsonObject }
        .single {
          it.getValue("username").jsonPrimitive.content == "service-account-trust-demo-cli"
        }
    val roles =
      account.getValue("clientRoles").jsonObject.getValue("realm-management").jsonArray.map {
        it.jsonPrimitive.content
      }
    assertEquals(setOf("manage-users", "view-users"), roles.toSet())
    assertEquals(2, roles.size)
  }

  @Test
  fun aGroupsBaseIsTaggedAndSuffixedThroughout() {
    val bundle = Seed.groupBase(ig, CodelabGroup(3))
    val copied = bundle.entryResources().map { "${it.resourceType()}/${it.id}" }.toSet()
    bundle.entryResources().forEach { record ->
      assertTrue(record.id!!.endsWith("-g3"), "${record.resourceType()}/${record.id}")
      assertTrue(
        record.meta!!.tag.any { it.system?.value == GROUP_SYSTEM && it.code?.value == "3" },
        "${record.id} untagged",
      )
    }
    val defaults = Seed.onesaBase(ig).entryResources().map { "${it.resourceType()}/${it.id}" }
    val sharedRefs = bundle.allReferences().filter { ref -> defaults.any { ref == it } }
    assertTrue(sharedRefs.isEmpty(), "references to default records: $sharedRefs")
    assertTrue(
      bundle.allReferences().all { it in copied },
      "dangling: ${bundle.allReferences() - copied}",
    )
    val locations = bundle.entryResources().filterIsInstance<Location>()
    assertEquals(2, locations.size)
    assertTrue(locations.all { it.name?.value?.endsWith(" 3") == true })
    val household = bundle.resource<Group>("TrustDemoHousehold-g3")
    assertEquals("Sengmany household 3", household.name?.value)
    assertEquals("HH-XXU-204-3", household.identifier.single().value?.value)
  }

  @Test
  fun aGroupsParentsBelongToItsFacility() {
    val bundle = Seed.groupBase(ig, CodelabGroup(3))
    val bounmy = bundle.resource<Patient>("TrustDemoBounmyPatient-g3")
    val khamla = bundle.resource<Patient>("TrustDemoKhamlaPatient-g3")
    assertEquals("Organization/TrustDemoLomaruDhc-g3", bounmy.managingOrganizationRef())
    assertEquals("Organization/TrustDemoLomaruDhc-g3", khamla.managingOrganizationRef())
    assertEquals("Bounmy3", bounmy.name.single().given.single().value)
    assertEquals("Khamla3", khamla.name.single().given.single().value)
  }

  @Test
  fun aGroupsParentRecordsAreItsOwn() {
    val bundle = Seed.parentRecords(LocalDate.parse("2026-11-30"), CodelabGroup(3))
    bundle.entryResources().forEach { record ->
      assertTrue(record.id!!.endsWith("-g3"), "${record.id}")
      assertTrue(
        record.meta!!.tag.any { it.system?.value == GROUP_SYSTEM && it.code?.value == "3" }
      )
    }
    val patients = bundle.allReferences()
    assertEquals(
      setOf("Patient/TrustDemoBounmyPatient-g3", "Patient/TrustDemoKhamlaPatient-g3"),
      patients,
    )
  }

  private fun fhirUser(user: JsonObject) =
    user["attributes"]?.jsonObject?.get("fhirUser")?.jsonArray?.single()?.jsonPrimitive?.content

  private companion object {
    const val REALM = "../../stack/onesa/keycloak/onesa-realm.json"
    const val KEYCLOAK_USER_ID = "http://ohs.dev/identifiers/keycloak-user-id"
  }
}
