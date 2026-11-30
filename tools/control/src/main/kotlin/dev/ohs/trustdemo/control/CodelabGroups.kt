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
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/** Adds and lists the numbered codelab groups, each a walled-off copy of the demo's cast. */
class CodelabGroups(
  private val onesa: FhirServer,
  private val kesaro: MedplumAdmin,
  private val logins: GroupLogins,
  private val keycloak: KeycloakAdmin,
  private val ananPassword: String,
) {
  /**
   * Completes the groups a login is tagged with but whose seeded logins are not all there, then
   * seeds new groups numbered after the highest tagged one, [count] in all. Each gets its logins
   * last, so a group whose seed failed keeps no logins and its number is reused by the next add.
   */
  suspend fun add(count: Int, today: LocalDate): List<Int> {
    if (count < 1) throw CliktError("Add at least one group, not ")
    val tagged = tagged()
    val unfinished = tagged.filterValues { it.isNotEmpty() }.keys.take(count)
    val first = (tagged.keys.maxOfOrNull { it.number } ?: 0) + 1
    val fresh = (first until first + count - unfinished.size).map(::CodelabGroup)
    return (unfinished + fresh)
      .onEach {
        seed(it, today)
        logins.ensure(it)
      }
      .map { it.number }
  }

  /** Writes the group's records on both servers; seeding is an upsert, so repeating it is safe. */
  suspend fun seed(group: CodelabGroup, today: LocalDate) {
    val ig = IgResources.all()
    onesa.transaction(Seed.groupBase(ig, group))
    onesa.transaction(Seed.parentRecords(today, group))
    kesaro.seedBase(ig, group)
    kesaro.ensureClinician(ananPassword, group)
    kesaro.seedJ1(ig, ChronoUnit.DAYS.between(IG_J3, today), group)
  }

  /**
   * Puts [group] back at its start once its story is wiped: its records seeded again, its staff
   * logins re-linked and the logins added to it deleted.
   */
  suspend fun reseed(group: CodelabGroup, today: LocalDate) {
    seed(group, today)
    logins.link(group)
    logins.removeAdded(group)
  }

  /**
   * Refuses [group] unless `groups add` finished it: its hospital and clinic on Medplum and its
   * four logins. Returns its Medplum accounts.
   */
  suspend fun requireSetUp(group: CodelabGroup): List<String> {
    val accounts = kesaro.findAccounts(group)
    if (accounts == null || group.missingFrom(keycloak.codelabGroups()).isNotEmpty()) {
      throw UsageError("Group ${group.number} is not set up — run `trust-demo groups add`")
    }
    return accounts
  }

  /** The groups that have logins, in number order. */
  suspend fun list(): List<CodelabGroup> =
    keycloak.codelabGroups().keys.sorted().map { CodelabGroup(it) }

  /** Each group a login is tagged with, in number order, with the seeded logins Keycloak lacks. */
  suspend fun tagged(): Map<CodelabGroup, List<String>> {
    val tagged = keycloak.codelabGroups()
    return tagged.keys.sorted().map(::CodelabGroup).associateWith { it.missingFrom(tagged) }
  }
}

private fun CodelabGroup.missingFrom(tagged: Map<Int, List<String>>) =
  logins.values.filterNot { it in tagged[number].orEmpty() }

/** What a participant needs to sign in to [group], without the password. */
fun CodelabGroup.describe(): String = buildString {
  appendLine("Group $number")
  logins.forEach { (persona, username) -> appendLine("  ${persona.name.lowercase()}: $username") }
  appendLine("  Anan: $ananEmail")
  appendLine("  Somsak N: $hospitalNumber")
  append("  password: TRUSTDEMO_USER_PASSWORD")
}
