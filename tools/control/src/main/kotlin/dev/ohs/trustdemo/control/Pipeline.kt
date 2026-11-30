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

import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import java.net.ConnectException
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay

private val POLL = 5.seconds
private const val MAX_POLLS = 60

/**
 * The analytics pipeline behind the dashboard. Its runs only add and update rows, so after a reset
 * a full run takes a fresh snapshot of the servers and a views run rebuilds the dashboard's tables
 * from it, without the records the reset deleted. The controller refuses a run while another one,
 * such as a scheduled incremental, is going.
 */
class Pipeline(private val url: String, engine: HttpClientEngine) {
  private val client = HttpClient(engine)

  /** What to tell the presenter about the rebuild, or null on a stack without the pipeline. */
  suspend fun rebuild(): String? =
    try {
      when (val refused = listOf("FULL", "VIEWS").firstOrNull { !run(it) }) {
        null -> "Rebuilt the dashboard's tables from a full analytics run"
        else ->
          "The analytics pipeline refused its $refused run: " +
            "the dashboard shows deleted records until the next reset"
      }
    } catch (_: ConnectException) {
      null
    }

  /** Starts a [mode] run once no other is going and waits for it to end; false when refused. */
  private suspend fun run(mode: String): Boolean {
    awaitIdle()
    if (!client.post("$url/run?runMode=$mode").status.isSuccess()) return false
    awaitIdle()
    return true
  }

  private suspend fun awaitIdle() {
    var polls = 0
    while ("\"RUNNING\"" in client.get("$url/status").bodyAsText() && polls++ < MAX_POLLS) {
      delay(POLL)
    }
  }
}
