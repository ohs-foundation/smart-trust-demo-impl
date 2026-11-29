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
package dev.ohs.trustdemo.onesa

import androidx.compose.material3.Text
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.savedstate.read
import dev.ohs.trustdemo.onesa.data.registration.RegistrationSummary
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class RegistrationNavigationTest {
  private val summary =
    RegistrationSummary(
      patientId = "child-1",
      childName = "Somsak Sengmany",
      birthDate = "2026-01-05",
      doses = listOf("Hep B, 2026-01-05"),
      referredTo = "Kesaro Paediatric Clinic",
      waiting = true,
    )

  @Test
  fun aSavedRegistrationOpensTheChildWithTheHouseholdBehindIt() = runComposeUiTest {
    lateinit var navController: NavHostController
    setContent {
      navController = rememberNavController()
      NavHost(navController, startDestination = "home") {
        composable("home") { Text("Home") }
        composable("groupProfile/{groupId}") { Text("Household") }
        composable(QUESTIONNAIRE_ROUTE) { Text("Form") }
        composable("patientProfile/{patientId}") { Text("Profile") }
      }
    }
    runOnIdle {
      navController.navigate("groupProfile/house")
      navController.navigate("questionnaireHost/TrustDemoHouseholdRegistration?groupId=house")
    }
    runOnIdle { navController.openRegistered(summary) }

    runOnIdle {
      val profile = navController.currentBackStackEntry!!
      assertEquals("patientProfile/{patientId}", profile.destination.route)
      assertEquals("child-1", profile.arguments?.read { getStringOrNull("patientId") })
      assertEquals(summary, profile.registered())
      assertEquals(
        "groupProfile/{groupId}",
        navController.previousBackStackEntry?.destination?.route,
      )
    }
  }
}
