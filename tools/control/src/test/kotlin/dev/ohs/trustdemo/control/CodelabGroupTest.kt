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
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class CodelabGroupTest {
  @Test
  fun aGroupNamesEverythingWithItsNumber() {
    val group = CodelabGroup(10)

    assertEquals("TrustDemoBounmyPatient-g10", group.id("TrustDemoBounmyPatient"))
    assertEquals("Somsak10", group.named("Somsak"))
    assertEquals("CRH-HN-G10-104377", group.hospitalNumber)
    assertEquals("vilay10", group.logins[Persona.CHW])
    assertEquals("anan10@kesaro.example", group.ananEmail)
  }

  @Test
  fun aScopeNarrowsEachTypeToItsFacility() {
    val grouped = Scope.of(CodelabGroup(2))

    assertEquals(
      mapOf("patient.organization" to "Organization/TrustDemoLomaruDhc-g2"),
      grouped.onesaParams("Immunization"),
    )
    assertEquals(setOf("organization"), grouped.onesaParams("Patient").keys)
    assertTrue(grouped.onesaParams("ConceptMap").isEmpty())
    assertFailsWith<IllegalArgumentException> { grouped.onesaParams("Bundle") }
    assertEquals(
      mapOf("member:Patient.organization" to "Organization/TrustDemoLomaruDhc"),
      Scope.default().onesaParams("Group"),
    )
  }
}
