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

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import java.net.ConnectException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.test.runTest

class PipelineTest {
  @Test
  fun aRebuildWaitsForEachRunThenRebuildsTheTables() = runTest {
    val statuses =
      ArrayDeque(listOf("RUNNING", "IDLE", "RUNNING", "IDLE", "IDLE", "RUNNING", "IDLE"))
    val calls = mutableListOf<String>()
    val engine = MockEngine { request ->
      if (request.method == HttpMethod.Get) {
        respond("""{"pipelineStatus":"${statuses.removeFirstOrNull() ?: "IDLE"}"}""")
      } else {
        calls += "POST ${request.url.parameters["runMode"]} after ${7 - statuses.size} looks"
        respond("SUCCESS")
      }
    }

    val said = Pipeline("http://pipeline", engine).rebuild()

    assertEquals(listOf("POST FULL after 2 looks", "POST VIEWS after 5 looks"), calls)
    assertEquals("Rebuilt the dashboard's tables from a full analytics run", said)
  }

  @Test
  fun aRefusedRunIsReported() = runTest {
    val engine = MockEngine { request ->
      if (request.method == HttpMethod.Get) respond("""{"pipelineStatus":"IDLE"}""")
      else respond("Another pipeline is running.", HttpStatusCode.InternalServerError)
    }

    val said = Pipeline("http://pipeline", engine).rebuild()

    assertEquals(
      "The analytics pipeline refused its FULL run: the dashboard shows deleted records until the next reset",
      said,
    )
  }

  @Test
  fun aStackWithoutThePipelineIsLeftAlone() = runTest {
    val engine = MockEngine { throw ConnectException("refused") }

    assertNull(Pipeline("http://pipeline", engine).rebuild())
  }
}
