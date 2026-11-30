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

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

private val TENANT_TYPES = listOf("Patient", "Immunization", "Provenance", "DocumentReference")

class MedplumTenancyTest {
  private val medplum = FakeMedplum()

  private suspend fun seeded() {
    medplum.admin.seedBase(ig)
    medplum.admin.ensureClinician("password")
  }

  private fun FakeMedplum.records(type: String) =
    stored.entries.filter { it.key.startsWith("$type/") }.map { it.value }

  private fun FakeMedplum.organizationId(igId: String) =
    stored.entries
      .single { it.key.startsWith("Organization/") && it.value.igId() == igId }
      .value
      .getValue("id")
      .jsonPrimitive
      .content

  private fun JsonObject.accounts() =
    this["meta"]?.jsonObject?.get("accounts")?.jsonArray.orEmpty().map {
      it.jsonObject.getValue("reference").jsonPrimitive.content
    }

  @Test
  fun clinicalRecordsAreScopedToTheOrganisationParameter() = runTest {
    seeded()
    val rules =
      medplum.records("AccessPolicy").single().getValue("resource").jsonArray.map { it.jsonObject }
    TENANT_TYPES.forEach { type ->
      val rule = rules.single { it.getValue("resourceType").jsonPrimitive.content == type }
      assertEquals("$type?_compartment=%organization", rule["criteria"]?.jsonPrimitive?.content)
    }
    assertTrue(rules.none { it["resourceType"]?.jsonPrimitive?.content == "Binary" })
    val device = rules.single { it.getValue("resourceType").jsonPrimitive.content == "Device" }
    assertNull(device["criteria"])
    assertEquals("true", device["readonly"]?.jsonPrimitive?.content)
  }

  @Test
  fun ananHasOneAccessEntryPerKesaroOrganisation() = runTest {
    seeded()
    val membership = medplum.records("ProjectMembership").single()
    val policy = medplum.stored.keys.single { it.startsWith("AccessPolicy/") }
    assertNull(membership["accessPolicy"])
    val access = membership.getValue("access").jsonArray.map { it.jsonObject }
    assertEquals(
      listOf(policy, policy),
      access.map { it.getValue("policy").jsonObject.getValue("reference").jsonPrimitive.content },
    )
    assertEquals(
      setOf(
        "Organization/${medplum.organizationId("TrustDemoKesaroHospital")}",
        "Organization/${medplum.organizationId("TrustDemoKesaroClinic")}",
      ),
      access
        .map { entry ->
          val parameter = entry.getValue("parameter").jsonArray.single().jsonObject
          assertEquals("organization", parameter.getValue("name").jsonPrimitive.content)
          parameter
            .getValue("valueReference")
            .jsonObject
            .getValue("reference")
            .jsonPrimitive
            .content
        }
        .toSet(),
    )
  }

  @Test
  fun aGroupsClinicianSeesOnlyItsHospitalAndClinic() = runTest {
    val group = CodelabGroup(4)
    seeded()
    medplum.admin.seedBase(ig, group)
    medplum.admin.ensureClinician("password", group)

    val membership =
      medplum.records("ProjectMembership").single {
        medplum.stored.getValue(it.profile()).igId() == "TrustDemoAnan-g4"
      }
    val access = membership.getValue("access").jsonArray.map { it.jsonObject }
    val organizations =
      access
        .map {
          it
            .getValue("parameter")
            .jsonArray
            .single()
            .jsonObject
            .getValue("valueReference")
            .jsonObject
            .getValue("reference")
            .jsonPrimitive
            .content
        }
        .toSet()
    assertEquals(
      setOf(
        "Organization/${medplum.organizationId("TrustDemoKesaroHospital-g4")}",
        "Organization/${medplum.organizationId("TrustDemoKesaroClinic-g4")}",
      ),
      organizations,
    )
    assertEquals(organizations.toList(), medplum.admin.accounts(group))
    assertEquals(
      listOf(
        "Organization/${medplum.organizationId("TrustDemoKesaroHospital")}",
        "Organization/${medplum.organizationId("TrustDemoKesaroClinic")}",
      ),
      medplum.admin.accounts(null),
    )
    assertEquals(2, medplum.records("ProjectMembership").size)
  }

  @Test
  fun aGroupsBaseRecordsAreItsOwnNumberedAndTagged() = runTest {
    val group = CodelabGroup(4)
    seeded()
    val before = medplum.stored.size
    medplum.admin.seedBase(ig, group)
    medplum.admin.seedBase(ig, group)

    assertEquals(before + 6, medplum.stored.size)
    val hospital =
      medplum.stored.getValue(
        "Organization/${medplum.organizationId("TrustDemoKesaroHospital-g4")}"
      )
    assertEquals(
      "Kesaro Provincial Hospital (demonstrator) 4",
      hospital.getValue("name").jsonPrimitive.content,
    )
    assertTrue("$GROUP_SYSTEM|4" in hospital.identifiers())
    val tagged = medplum.stored.values.filter { it.tags().contains("4") }
    assertEquals(6, tagged.size)
    assertTrue(tagged.none { it.igId()?.endsWith("-g4") != true })
    val anan = medplum.stored.values.single { it.igId() == "TrustDemoAnan-g4" }
    assertEquals(
      "Anan4",
      anan
        .getValue("name")
        .jsonArray
        .first()
        .jsonObject
        .getValue("given")
        .jsonArray
        .first()
        .jsonPrimitive
        .content,
    )
    assertEquals(
      "Dr Anan4",
      anan.getValue("name").jsonArray.first().jsonObject.getValue("text").jsonPrimitive.content,
    )
    val location = medplum.stored.values.single { it.igId() == "TrustDemoKesaroHospitalLoc-g4" }
    assertEquals(
      listOf("Organization/${medplum.organizationId("TrustDemoKesaroHospital-g4")}"),
      location.accounts(),
    )
    assertTrue(medplum.stored.values.none { it.igId() == "TrustDemoClinicViewer-g4" })
  }

  private fun JsonObject.profile() =
    getValue("profile").jsonObject.getValue("reference").jsonPrimitive.content

  private fun JsonObject.tags() =
    this["meta"]
      ?.jsonObject
      ?.get("tag")
      ?.jsonArray
      .orEmpty()
      .filter { it.jsonObject["system"]?.jsonPrimitive?.content == GROUP_SYSTEM }
      .map { it.jsonObject.getValue("code").jsonPrimitive.content }

  @Test
  fun membershipThatPredatesTenancyIsRewrittenNotDuplicated() = runTest {
    seeded()
    val key = medplum.stored.keys.single { it.startsWith("ProjectMembership/") }
    medplum.stored[key] = JsonObject(medplum.stored.getValue(key) - "access")
    medplum.admin.ensureClinician("password")
    assertEquals(1, medplum.records("ProjectMembership").size)
    assertEquals(2, medplum.records("ProjectMembership").single().getValue("access").jsonArray.size)
  }

  @Test
  fun baseRecordsAreWrittenIntoTheirOrganisationsCompartment() = runTest {
    seeded()
    val hospital = "Organization/${medplum.organizationId("TrustDemoKesaroHospital")}"
    val clinic = "Organization/${medplum.organizationId("TrustDemoKesaroClinic")}"
    assertEquals(listOf(hospital), medplum.records("Location").single().accounts())
    assertEquals(
      setOf(hospital, clinic),
      medplum.records("PractitionerRole").flatMap { it.accounts() }.toSet(),
    )
    assertEquals(listOf(clinic), medplum.records("Device").single().accounts())
  }

  @Test
  fun theFacilityClientIsOnePublicApplicationWhoseRedirectIsItsOrigin() = runTest {
    medplum.admin.seedBase(ig)
    val first = medplum.admin.ensureClientApplication("http://client.test:8480")
    val second = medplum.admin.ensureClientApplication("http://client.test:8480")
    assertEquals(first, second)
    val app = medplum.records("ClientApplication").single()
    assertEquals("taifafeki-facility-client", app["name"]?.jsonPrimitive?.contentOrNull)
    assertEquals("http://client.test:8480", app["redirectUri"]?.jsonPrimitive?.contentOrNull)
  }
}
