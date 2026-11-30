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

import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class CodelabGroupsTest {
  private val today = LocalDate.of(2026, 11, 14)
  private val hapi = FakeStoryHapi()
  private val medplum = FakeMedplum()
  private val keycloak = FakeKeycloak()
  private val groups =
    CodelabGroups(
      hapi.server,
      medplum.admin,
      GroupLogins(hapi.server, keycloak.admin, "pw"),
      keycloak.admin,
      "pw",
    )

  @Test
  fun theFirstAddNumbersFromOne() = runTest {
    assertEquals(listOf(1, 2), groups.add(2, today))
    assertEquals(listOf(1, 2), groups.list().map { it.number })
  }

  @Test
  fun aLaterAddContinues() = runTest {
    (1..10).forEach { loggedIn(CodelabGroup(it)) }

    assertEquals(listOf(11, 12, 13, 14, 15), groups.add(5, today))
  }

  @Test
  fun aGroupWithoutLoginsIsCompletedByTheNextAdd() = runTest {
    groups.seed(CodelabGroup(3), today)
    (1..2).forEach { loggedIn(CodelabGroup(it)) }

    assertEquals(listOf(3), groups.add(1, today))
    assertEquals(CodelabGroup(3).logins.values.toList(), keycloak.admin.codelabGroups().getValue(3))
  }

  @Test
  fun aGroupMissingSomeLoginsIsCompletedFirstWithOneSomsak() = runTest {
    val half = CodelabGroup(1)
    groups.seed(half, today)
    tagged(half.logins.getValue(Persona.CHW), 1)
    loggedIn(CodelabGroup(2))

    assertEquals(listOf(1, 3), groups.add(2, today))
    assertEquals(half.logins.values.toSet(), keycloak.admin.codelabGroups().getValue(1).toSet())
    assertEquals(1, medplum.records("Patient", half.hospitalNumber))
    assertEquals(2, medplum.records("DocumentReference", half.hospitalNumber))
  }

  private suspend fun loggedIn(group: CodelabGroup) =
    group.logins.values.forEach { tagged(it, group.number) }

  private fun FakeMedplum.records(type: String, hospitalNumber: String) =
    stored.values.count { it.text("resourceType") == type && it.hasIdentifier(hospitalNumber) }

  private suspend fun tagged(username: String, number: Int) {
    keycloak.admin.create(
      buildJsonObject {
        put("username", username)
        put(
          "attributes",
          buildJsonObject { put("codelabGroup", JsonArray(listOf(JsonPrimitive("$number")))) },
        )
      }
    )
  }
}
