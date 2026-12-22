package com.zonik.app.ai

import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.common.GenAiException
import com.google.mlkit.genai.prompt.Generation
import com.google.mlkit.genai.prompt.GenerativeModel
import com.zonik.app.data.DebugLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException

/**
 * Gemini Nano, the AI model built into some phones (Pixel 9 and later, among others),
 * through ML Kit's Prompt API. Android keeps and updates the model; the app only asks
 * whether it is there. It answers only while the app is on screen.
 */
@Singleton
class PhoneAi @Inject constructor() {

    sealed interface State {
        data object Checking : State
        data object Ready : State
        /** The phone can have the model but hasn't downloaded it. */
        data class NotDownloaded(val failed: Boolean = false) : State
        /** [bytes] is null until Android reports progress. */
        data class Downloading(val bytes: Long?) : State
        data object Unavailable : State
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _state = MutableStateFlow<State>(State.Checking)
    val state: StateFlow<State> = _state.asStateFlow()

    @Volatile private var client: GenerativeModel? = null
    @Volatile private var downloading = false

    private fun model(): GenerativeModel = client ?: Generation.getClient().also { client = it }

    /** Ask Android again. Any failure (no AI service, an old system) counts as unavailable. */
    suspend fun refresh(): State {
        if (downloading) return _state.value
        val now = try {
            when (model().checkStatus()) {
                FeatureStatus.AVAILABLE -> State.Ready
                FeatureStatus.DOWNLOADABLE -> State.NotDownloaded()
                FeatureStatus.DOWNLOADING -> State.Downloading(null)
                else -> State.Unavailable
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            DebugLog.w(TAG, "status check failed: ${e.message}")
            State.Unavailable
        }
        if (now != _state.value) DebugLog.d(TAG, "Gemini Nano: $now")
        _state.value = now
        return now
    }

    /** Ask Android to download the model. Survives leaving the settings screen. */
    fun download() {
        if (downloading) return
        downloading = true
        _state.value = State.Downloading(null)
        scope.launch {
            var done = false
            try {
                model().download().collect { s ->
                    when (s) {
                        is DownloadStatus.DownloadProgress -> _state.value = State.Downloading(s.totalBytesDownloaded)
                        is DownloadStatus.DownloadCompleted -> done = true
                        is DownloadStatus.DownloadFailed -> DebugLog.w(TAG, "model download failed: ${s.e.message}")
                        else -> Unit
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                DebugLog.w(TAG, "model download failed: ${e.message}")
            } finally {
                downloading = false
            }
            if (done) refresh() else _state.value = State.NotDownloaded(failed = true)
        }
    }

    /** Load the model while the user is still speaking, so the answer comes sooner. */
    fun warmUp() {
        scope.launch {
            try {
                if (refresh() == State.Ready) model().warmup()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                DebugLog.w(TAG, "warm-up failed: ${e.message}")
            }
        }
    }

    /** The model's reply, or null when it isn't ready, refuses or takes too long. */
    suspend fun ask(prompt: String, timeoutMs: Long): String? {
        if (refresh() != State.Ready) return null
        val started = System.currentTimeMillis()
        return try {
            val text = withTimeoutOrNull(timeoutMs) {
                model().generateContent(prompt).candidates.firstOrNull()?.text
            }
            val took = System.currentTimeMillis() - started
            if (text == null) DebugLog.w(TAG, "no answer after $took ms") else DebugLog.d(TAG, "answered in $took ms")
            text
        } catch (e: CancellationException) {
            throw e
        } catch (e: GenAiException) {
            DebugLog.w(TAG, "error ${e.errorCode}: ${e.message}")
            null
        } catch (e: Throwable) {
            DebugLog.w(TAG, "failed: ${e.message}")
            null
        }
    }

    private companion object {
        const val TAG = "PhoneAi"
    }
}
