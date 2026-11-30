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
package dev.ohs.trustdemo.onesa.data.repository

import dev.ohs.fhir.model.r4.Group
import dev.ohs.fhir.model.r4.Patient
import dev.ohs.fhir.model.r4.RelatedPerson
import dev.ohs.fhir.model.r4.Resource
import dev.ohs.trustdemo.onesa.data.verification.ReferralInbox
import dev.ohs.trustdemo.onesa.util.FhirJson
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/** The household and referral screens read the IG's own records. */
class HouseholdsTest {
  private fun ig(name: String): Resource =
    FhirJson.instance.decodeFromString(
      Resource.serializer(),
      File("../../../ig/resources/$name.json").readText(),
    )

  private val group = ig("Group-TrustDemoHousehold") as Group
  private val bounmy = ig("Patient-TrustDemoBounmyPatient") as Patient
  private val khamla = ig("Patient-TrustDemoKhamlaPatient") as Patient
  private val somsak = ig("Patient-TrustDemoSomsak") as Patient
  private val related =
    listOf(ig("RelatedPerson-TrustDemoBounmy"), ig("RelatedPerson-TrustDemoKhamla")).map {
      it as RelatedPerson
    }

  @Test
  fun rolesComeFromTheManagingEntityAndTheParentsRecords() {
    val roles = householdRoles(group, listOf(bounmy, khamla, somsak), related)

    assertEquals("TrustDemoBounmyPatient", roles.headMemberId)
    assertEquals(
      mapOf(
        "TrustDemoBounmyPatient" to "FTH",
        "TrustDemoKhamlaPatient" to "MTH",
        "TrustDemoSomsak" to "CHILD",
      ),
      roles.relations,
    )
    assertEquals(
      HouseholdRoles(),
      householdRoles(group.copy(managingEntity = null), listOf(bounmy, khamla), emptyList()),
    )
  }

  @Test
  fun aSpouseLinkNamesASpouseAndNeverAChild() {
    fun spouse(id: String, of: Patient) =
      FhirJson.instance.decodeFromString(
        RelatedPerson.serializer(),
        """{"resourceType":"RelatedPerson","id":"$id","patient":{"reference":"Patient/${of.id}"},
          "relationship":[{"coding":[{"system":"http://terminology.hl7.org/CodeSystem/v3-RoleCode",
          "code":"SPS"}]}]}""",
      )
    fun Patient.linkedFirst(to: RelatedPerson, keep: Boolean): Patient {
      val json = FhirJson.instance.encodeToJsonElement(Patient.serializer(), this).jsonObject
      val own = buildJsonObject {
        put("other", buildJsonObject { put("reference", "RelatedPerson/${to.id}") })
        put("type", "seealso")
      }
      val links =
        JsonArray(listOf(own) + if (keep) json["link"]?.jsonArray.orEmpty() else emptyList())
      return FhirJson.instance.decodeFromJsonElement(
        Patient.serializer(),
        JsonObject(json + ("link" to links)),
      )
    }
    val bounmySpouse = spouse("TrustDemoBounmySpouse", khamla)
    val khamlaSpouse = spouse("TrustDemoKhamlaSpouse", bounmy)
    val spouses = listOf(bounmySpouse, khamlaSpouse)

    assertEquals(
      HouseholdRoles(
        relations = mapOf("TrustDemoBounmyPatient" to "SPS", "TrustDemoKhamlaPatient" to "SPS")
      ),
      householdRoles(
        group.copy(managingEntity = null),
        listOf(
          bounmy.linkedFirst(bounmySpouse, keep = false),
          khamla.linkedFirst(khamlaSpouse, keep = false),
        ),
        spouses,
      ),
    )
    val registered =
      householdRoles(
        group,
        listOf(
          bounmy.linkedFirst(bounmySpouse, keep = true),
          khamla.linkedFirst(khamlaSpouse, keep = true),
          somsak,
        ),
        spouses + related,
      )
    assertEquals("TrustDemoBounmyPatient", registered.headMemberId)
    assertEquals(
      mapOf(
        "TrustDemoBounmyPatient" to "FTH",
        "TrustDemoKhamlaPatient" to "MTH",
        "TrustDemoSomsak" to "CHILD",
      ),
      registered.relations,
    )
  }

  @Test
  fun theRegisterAndTheProfileShowTheHeadAndTheHouseholdId() = runTest {
    val repository = InMemorySampleFhirRepository()
    (listOf(group, bounmy, khamla, somsak) + related).forEach { repository.upsert(it) }
    val groups = GroupRepository(repository)

    val row = groups.getGroups().single()
    assertEquals("HH-XXU-204", row.householdId)
    assertEquals(listOf("TrustDemoOnesaHousehold"), groups.householdProfiles())
    assertEquals("Bounmy Sengmany", personName(row.headGivenName, row.headFamilyName))

    val profile = groups.getGroupProfile("TrustDemoHousehold")
    assertEquals("TrustDemoBounmyPatient", profile.headMemberId)
    assertEquals(listOf("FTH", "MTH", "CHILD"), profile.members.map { it.relationshipCode })
  }

  @Test
  fun agesAreWeeksThenMonthsThenYears() {
    val today = LocalDate(2026, 10, 28)
    assertEquals("4w", shortAge("2026-09-30", today))
    assertEquals("12m", shortAge("2025-10-28", today))
    assertEquals("29y", shortAge("1997-03-01", today))
    assertEquals(null, shortAge(null, today))
  }

  @Test
  fun theChwSeesOnlyTheReferralsSheSent() = runTest {
    val repository = InMemorySampleFhirRepository()
    val referral = ig("ServiceRequest-TrustDemoJ2Referral")
    listOf(referral, somsak, ig("Organization-TrustDemoLomaruDhc")).forEach {
      repository.upsert(it)
    }
    val inbox = ReferralInbox(repository)

    val sent = inbox.sent("TrustDemoVilay").single()
    assertEquals("Somsak Sengmany", sent.patientName)
    assertEquals("Lomaru District Health Center (demonstrator)", sent.performer)
    assertEquals("active", sent.status)
    assertEquals(emptyList(), inbox.sent("TrustDemoChanthason"))
  }
}
