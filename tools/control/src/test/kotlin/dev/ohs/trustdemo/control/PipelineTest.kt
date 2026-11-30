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
import java.net.ConnectException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.test.runTest

class PipelineTest {
  @Test
  fun aFullRunWaitsForTheRunningPipeline() = runTest {
    val statuses = ArrayDeque(listOf("RUNNING", "RUNNING", "IDLE"))
    val calls = mutableListOf<String>()
    val engine = MockEngine { request ->
      calls += "${request.method.value} ${request.url.encodedPath}"
      if (request.method == HttpMethod.Get) {
        respond("""{"pipelineStatus":"${statuses.removeFirst()}"}""")
      } else {
        respond("SUCCESS")
      }
    }

    Pipeline("http://pipeline", engine).startFullRun()

    assertEquals(listOf("GET /status", "GET /status", "GET /status", "POST /run"), calls)
  }

  @Test
  fun aStackWithoutThePipelineIsLeftAlone() = runTest {
    val engine = MockEngine { throw ConnectException("refused") }

    assertNull(Pipeline("http://pipeline", engine).startFullRun())
  }
}
