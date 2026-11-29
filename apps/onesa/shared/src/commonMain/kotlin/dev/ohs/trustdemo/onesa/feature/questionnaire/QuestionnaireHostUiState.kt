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
package dev.ohs.trustdemo.onesa.feature.questionnaire

import dev.ohs.fhir.model.r4.QuestionnaireResponse
import dev.ohs.trustdemo.onesa.data.registration.NewbornRegistration

sealed interface QuestionnaireHostUiState {
  data object Loading : QuestionnaireHostUiState

  /** The form; [problem] says why its answers were refused, the answers kept. */
  data class Ready(val questionnaireJson: String, val title: String?, val problem: String? = null) :
    QuestionnaireHostUiState

  /** S3; [saving] once the CHW confirmed, until the registration is in. */
  data class Reviewing(
    val questionnaireJson: String,
    val title: String?,
    val response: QuestionnaireResponse,
    val review: NewbornReview,
    val saving: Boolean = false,
  ) : QuestionnaireHostUiState {
    val urgent: Boolean
      get() = review.review.referral?.priority == NewbornRegistration.URGENT
  }

  data class Submitting(val questionnaireJson: String, val title: String?) :
    QuestionnaireHostUiState

  data class Submitted(val result: QuestionnaireSubmissionResult) : QuestionnaireHostUiState

  data class Error(val message: String) : QuestionnaireHostUiState
}
