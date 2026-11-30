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
  private fun controller(
    statuses: List<String>,
    failed: Set<String> = emptySet(),
    posts: MutableList<String> = mutableListOf(),
  ): MockEngine {
    val queue = ArrayDeque(statuses)
    var last = ""
    return MockEngine { request ->
      when {
        request.method == HttpMethod.Post -> {
          last = request.url.parameters["runMode"].orEmpty()
          posts += "$last after ${statuses.size - queue.size} looks"
          respond("SUCCESS")
        }
        request.url.encodedPath == "/download-error-log" ->
          if (last in failed) respond("Pipeline execution failed")
          else respond("", HttpStatusCode.InternalServerError)
        else -> respond("""{"pipelineStatus":"${queue.removeFirstOrNull() ?: "IDLE"}"}""")
      }
    }
  }

  @Test
  fun aRebuildWaitsForEachRunThenRebuildsTheTables() = runTest {
    val posts = mutableListOf<String>()
    val said = mutableListOf<String>()
    val engine =
      controller(listOf("RUNNING", "RUNNING", "IDLE", "RUNNING", "IDLE", "IDLE"), posts = posts)

    val outcome = Pipeline("http://pipeline", engine).rebuild { said += it }

    assertEquals(listOf("FULL after 3 looks", "VIEWS after 6 looks"), posts)
    assertEquals(listOf("Rebuilding the dashboard's tables from a full analytics run"), said)
    assertEquals("Rebuilt the dashboard's tables", outcome)
  }

  @Test
  fun aFailedRunIsReported() = runTest {
    val outcome =
      Pipeline("http://pipeline", controller(emptyList(), failed = setOf("FULL"))).rebuild()

    assertEquals(
      "The analytics pipeline's FULL run did not succeed: " +
        "the dashboard shows deleted records until the next reset",
      outcome,
    )
  }

  @Test
  fun aStackWithoutThePipelineIsLeftAlone() = runTest {
    val engine = MockEngine { throw ConnectException("refused") }

    assertNull(Pipeline("http://pipeline", engine).rebuild())
  }
}
