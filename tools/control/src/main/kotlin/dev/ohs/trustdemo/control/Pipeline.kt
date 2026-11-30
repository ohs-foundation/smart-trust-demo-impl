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
import io.ktor.client.request.post
import io.ktor.http.isSuccess
import java.net.ConnectException

/**
 * The analytics pipeline behind the dashboard. Its incremental runs only add and update records, so
 * a reset starts a full run, which rebuilds the tables without the records the reset deleted.
 */
class Pipeline(private val url: String, engine: HttpClientEngine) {
  private val client = HttpClient(engine)

  /** What to tell the presenter about the run, or null on a stack without the pipeline. */
  suspend fun startFullRun(): String? {
    val response =
      try {
        client.post("$url/run?runMode=FULL")
      } catch (_: ConnectException) {
        return null
      }
    return if (response.status.isSuccess()) {
      "Started a full analytics run; the dashboard catches up in a few minutes"
    } else {
      "The analytics pipeline started no full run (${response.status}): " +
        "the dashboard shows deleted records until it does"
    }
  }
}
