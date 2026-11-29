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

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.ohs.fhir.model.r4.Questionnaire as QuestionnaireR4
import dev.ohs.fhir.model.r4.QuestionnaireResponse
import dev.ohs.trustdemo.onesa.data.registration.AnswersRefusedException
import dev.ohs.trustdemo.onesa.generateId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Screen-level state holder for hosting a single questionnaire. All FHIR work is delegated to
 * [QuestionnaireService].
 */
class QuestionnaireHostViewModel(
  private val questionnaireId: String,
  private val launchContext: QuestionnaireLaunchContext,
  private val questionnaireService: QuestionnaireService,
) : ViewModel() {

  private val _uiState =
    MutableStateFlow<QuestionnaireHostUiState>(QuestionnaireHostUiState.Loading)
  val uiState: StateFlow<QuestionnaireHostUiState> = _uiState.asStateFlow()

  private var loadedQuestionnaire: QuestionnaireR4? = null
  private val submissionKey = generateId()

  init {
    load()
  }

  fun load() {
    _uiState.value = QuestionnaireHostUiState.Loading
    viewModelScope.launch {
      runCatching {
          val questionnaire = questionnaireService.getQuestionnaire(questionnaireId)
          loadedQuestionnaire = questionnaire
          questionnaireService.prepareForLaunch(questionnaire, launchContext) to
            questionnaire.title?.value
        }
        .onSuccess { (json, title) -> _uiState.value = QuestionnaireHostUiState.Ready(json, title) }
        .onFailure { throwable ->
          _uiState.value =
            QuestionnaireHostUiState.Error(throwable.message ?: "Failed to load questionnaire.")
        }
    }
  }

  /** A newborn's registration goes to review (S3) first; any other form is submitted. */
  fun onSubmit(response: QuestionnaireResponse) {
    val current = _uiState.value as? QuestionnaireHostUiState.Ready ?: return
    if (questionnaireId != QuestionnaireIds.NEWBORN_REGISTRATION) {
      submit(response, current.questionnaireJson, current.title)
      return
    }
    _uiState.value = QuestionnaireHostUiState.Submitting(current.questionnaireJson, current.title)
    viewModelScope.launch {
      runCatching { questionnaireService.reviewNewborn(response, launchContext, submissionKey) }
        .onSuccess { review ->
          _uiState.value =
            QuestionnaireHostUiState.Reviewing(
              current.questionnaireJson,
              current.title,
              response,
              review,
            )
        }
        .onFailure { throwable ->
          _uiState.value =
            if (throwable is AnswersRefusedException) {
              current.copy(problem = throwable.message)
            } else {
              QuestionnaireHostUiState.Error(
                throwable.message ?: "Failed to review the registration."
              )
            }
        }
    }
  }

  /** The CHW marks the referral urgent or routine; the review is read back again. */
  fun priority(urgent: Boolean) {
    val reviewing = _uiState.value as? QuestionnaireHostUiState.Reviewing ?: return
    if (reviewing.saving || reviewing.urgent == urgent) return
    viewModelScope.launch {
      runCatching {
          questionnaireService.reviewNewborn(
            reviewing.response,
            launchContext,
            submissionKey,
            urgent,
          )
        }
        .onSuccess { review -> _uiState.value = reviewing.copy(review = review) }
        .onFailure { throwable ->
          _uiState.value =
            QuestionnaireHostUiState.Error(
              throwable.message ?: "Failed to review the registration."
            )
        }
    }
  }

  /** Sends the registration under review; the review stays on screen until it is in. */
  fun confirm() {
    val reviewing = _uiState.value as? QuestionnaireHostUiState.Reviewing ?: return
    if (reviewing.saving) return
    _uiState.value = reviewing.copy(saving = true)
    send(reviewing.response, reviewing.urgent)
  }

  /** Goes back from the review to the form, its answers kept; not once it is being saved. */
  fun edit() {
    val reviewing = _uiState.value as? QuestionnaireHostUiState.Reviewing ?: return
    if (reviewing.saving) return
    _uiState.value = QuestionnaireHostUiState.Ready(reviewing.questionnaireJson, reviewing.title)
  }

  private fun submit(response: QuestionnaireResponse, questionnaireJson: String, title: String?) {
    _uiState.value = QuestionnaireHostUiState.Submitting(questionnaireJson, title)
    send(response)
  }

  private fun send(response: QuestionnaireResponse, urgent: Boolean = false) {
    val questionnaire = loadedQuestionnaire ?: return
    viewModelScope.launch {
      runCatching {
          questionnaireService.submit(questionnaire, response, launchContext, submissionKey, urgent)
        }
        .onSuccess { result -> _uiState.value = QuestionnaireHostUiState.Submitted(result) }
        .onFailure { throwable ->
          _uiState.value =
            QuestionnaireHostUiState.Error(throwable.message ?: "Failed to submit questionnaire.")
        }
    }
  }
}
