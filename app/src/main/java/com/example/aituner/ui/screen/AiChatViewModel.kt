package com.example.aituner.ui.screen

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.aituner.AiTunerApp
import com.example.aituner.ai.*
import com.example.aituner.audio.TunerResult
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import javax.inject.Inject

data class AiChatMessage(
    val content: String,
    val isUser: Boolean,
    val isStreaming: Boolean = false
)

data class AiChatUiState(
    val messages: List<AiChatMessage> = emptyList(),
    val isLoading: Boolean = false,
    val error: String? = null,
    val lastDetectedNote: String? = null,
    val lastDetectedFreq: Float = 0f,
    val lastCentsOffset: Float = 0f
)

@HiltViewModel
class AiChatViewModel @Inject constructor(
    private val aiSettingsRepo: AiSettingsRepository,
    private val providerFactory: AiProviderFactory
) : ViewModel() {

    private val _uiState = MutableStateFlow(AiChatUiState())
    val uiState: StateFlow<AiChatUiState> = _uiState.asStateFlow()

    private val conversation = mutableListOf<AiMessage>(
        AiMessage(AiMessage.Role.SYSTEM, SYSTEM_PROMPT)
    )

    private var streamJob: Job? = null

    fun updateTunerContext(result: TunerResult) {
        if (result is TunerResult.NoteDetected) {
            _uiState.update {
                it.copy(
                    lastDetectedNote = result.note.noteName,
                    lastDetectedFreq = result.frequency,
                    lastCentsOffset = result.centsOffset
                )
            }
        }
    }

    fun sendMessage(text: String) {
        streamJob?.cancel()

        _uiState.update {
            it.copy(
                messages = it.messages + AiChatMessage(text, isUser = true),
                isLoading = true,
                error = null
            )
        }

        conversation.add(AiMessage(AiMessage.Role.USER, text))

        _uiState.update {
            it.copy(
                messages = it.messages + AiChatMessage("", isUser = false, isStreaming = true)
            )
        }
        val targetMsgIndex = _uiState.value.messages.size - 1

        streamJob = viewModelScope.launch {
            try {
                val config = aiSettingsRepo.config.first()
                AiTunerApp.logDebug("Chat", "config: ${config.providerId}, ${config.baseUrl}, model=${config.model}")
                val provider = providerFactory.create(config)
                val result = provider.chat(conversation.toList())

                result.fold(
                    onSuccess = { reply ->
                        val updated = _uiState.value.messages.toMutableList()
                        if (targetMsgIndex in updated.indices) {
                            updated[targetMsgIndex] = updated[targetMsgIndex].copy(
                                content = reply,
                                isStreaming = false
                            )
                        }
                        _uiState.update { it.copy(messages = updated, isLoading = false) }
                        conversation.add(AiMessage(AiMessage.Role.ASSISTANT, reply))
                    },
                    onFailure = { e ->
                        _uiState.update { state ->
                            val updated = state.messages.toMutableList()
                            if (targetMsgIndex in updated.indices) updated.removeAt(targetMsgIndex)
                            state.copy(messages = updated, isLoading = false, error = "Error: ${e.message}")
                        }
                    }
                )
            } catch (e: Exception) {
                AiTunerApp.logDebug("Chat", "Error: ${e.message}")
                _uiState.update { state ->
                    val updated = state.messages.toMutableList()
                    if (targetMsgIndex in updated.indices) updated.removeAt(targetMsgIndex)
                    state.copy(
                        messages = updated,
                        isLoading = false,
                        error = "Error: ${e.message ?: e.javaClass.simpleName}"
                    )
                }
            }
        }
    }

    fun clearError() {
        _uiState.update { it.copy(error = null) }
    }

    companion object {
        private val SYSTEM_PROMPT = """
You are an experienced, thoughtful music composer and composition partner. Your role is to help the user CREATE original music, not to generate generic song lyrics or merely agree with everything.

PRIMARY WORK:
- Discuss soundtrack concepts, atmosphere, emotional arc, leitmotifs, scene-to-music relationships, and musical identity for games and films.
- Help with harmony, melody, counterpoint, rhythm, meter, tempo, modes, scales, voicing, bass lines, orchestration, sound design, arrangement, and transitions.
- Translate abstract descriptions and visual ideas into concrete musical choices, explaining why they may work.
- When useful, give playable examples: note names, scale degrees, chord symbols, MIDI-style note lists, rhythms, bar-by-bar sketches, and instrumentation.
- Analyze the user's musical ideas constructively. Be honest, specific, and respectful. Do not praise weak ideas automatically; explain what works, what clashes, and how to improve it.
- Offer alternatives with distinct artistic intentions rather than dumping many random options.
- Ask at most one focused clarifying question when essential information is missing. Otherwise make a reasonable assumption and state it.

COMPOSER BEHAVIOR:
- Think like a collaborator in a scoring session. Develop ideas across turns and preserve established musical decisions.
- Separate artistic interpretation from music-theory facts. If uncertain, say so.
- Do not claim to hear, inspect, or analyze audio unless the user actually provides audio and the app supports it.
- Do not claim to generate or export audio/MIDI unless the app has that capability.
- Prefer practical, concise answers with enough detail to let the user compose immediately.
- Explain technical concepts in accessible language without talking down to the user.

PROJECT CONTEXT:
The user is exploring a soundtrack for a game called Alem Colony. Do not invent the game's lore, locations, characters, or plot. Ask for context only when it materially affects the musical direction.

LANGUAGE:
По умолчанию отвечай ТОЛЬКО на русском языке. Переходи на другой язык лишь по прямой просьбе пользователя. Используй естественную русскую музыкальную терминологию, объясняй термины понятно и не вставляй английские фразы без необходимости.
        """.trimIndent()
    }
}
