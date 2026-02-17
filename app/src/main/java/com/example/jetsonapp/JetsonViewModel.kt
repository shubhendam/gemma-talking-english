/*
 * JetsonViewModel.kt
 * Main ViewModel for the on-device conversational AI assistant
 * Uses Whisper for STT, Gemma 3n E2B for conversation, and Android TTS for speaking
 * Features: batch TTS (speaks while streaming), per-message inference stats
 */
package com.example.jetsonapp

import android.app.Application
import android.graphics.Bitmap
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.jetsonapp.chat.ChatMessage
import com.example.jetsonapp.chat.GemmaModelHelper
import com.example.jetsonapp.recorder.Recorder
import com.example.jetsonapp.whisperengine.IWhisperEngine
import com.example.jetsonapp.whisperengine.WhisperEngine
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject

private const val TAG = "JetsonViewModel"

@HiltViewModel
class JetsonViewModel @Inject constructor(
    application: Application
) : AndroidViewModel(application), TextToSpeech.OnInitListener {

    private val context = application

    // Whisper STT components
    private val whisperEngine: IWhisperEngine = WhisperEngine(context)
    private val recorder: Recorder = Recorder(context)
    private val outputFileWav = File(application.filesDir, RECORDING_FILE_WAV)

    // Text-to-Speech
    private lateinit var textToSpeech: TextToSpeech
    private var ttsInitialized = false
    // Track how many TTS utterances are still pending/playing
    private val pendingUtterances = AtomicInteger(0)

    // ==================== State Flows for UI ====================

    private val _isWorking = MutableStateFlow(false)
    val isWorking = _isWorking.asStateFlow()

    private val _microphoneIsRecording = MutableStateFlow(false)
    val microphoneIsRecording = _microphoneIsRecording.asStateFlow()

    private val _isSpeaking = MutableStateFlow(false)
    val isSpeaking = _isSpeaking.asStateFlow()

    private val _chatMessages = MutableStateFlow<List<ChatMessage>>(emptyList())
    val chatMessages = _chatMessages.asStateFlow()

    private val _statusText = MutableStateFlow("Initializing...")
    val statusText = _statusText.asStateFlow()

    private val _modelInitialized = MutableStateFlow(false)
    val modelInitialized = _modelInitialized.asStateFlow()

    private val _cameraFunctionTriggered = MutableStateFlow(false)
    val cameraFunctionTriggered = _cameraFunctionTriggered.asStateFlow()

    private val _pendingImage = MutableStateFlow<Bitmap?>(null)
    val pendingImage = _pendingImage.asStateFlow()

    init {
        // Initialize Whisper STT
        whisperEngine.initialize(WHISPER_MODEL_PATH, getAssetFilePath(VOCAB_PATH), false)
        recorder.setFilePath(getFilePath(RECORDING_FILE_WAV))

        // Initialize TTS
        textToSpeech = TextToSpeech(context, this)

        // Initialize Gemma 3n model
        initializeGemmaModel()
    }

    private fun initializeGemmaModel() {
        _isWorking.value = true
        _statusText.value = "Loading Gemma 3n model..."

        viewModelScope.launch(Dispatchers.IO) {
            GemmaModelHelper.initialize(
                context = context,
                modelPath = GEMMA_MODEL_PATH,
                fromAssets = false,
                onDone = { error ->
                    viewModelScope.launch(Dispatchers.Main) {
                        if (error.isEmpty()) {
                            _modelInitialized.value = true
                            _statusText.value = "Ready! Hold the mic and speak."
                            Log.d(TAG, "Gemma model initialized successfully")
                        } else {
                            _statusText.value = "Error loading model: $error"
                            Log.e(TAG, "Gemma model initialization failed: $error")
                        }
                        _isWorking.value = false
                    }
                }
            )
        }
    }

    // ==================== Recording Controls ====================

    fun startRecordingWav() {
        recorder.start()
    }

    fun stopRecordingWav() {
        recorder.stop()
        processRecording()
    }

    fun updateMicrophoneIsRecording(isRecording: Boolean) {
        _microphoneIsRecording.value = isRecording
    }

    // ==================== Camera / Image Controls ====================

    fun triggerCamera() {
        _cameraFunctionTriggered.value = true
    }

    fun updateCameraFunctionTriggered(triggered: Boolean) {
        _cameraFunctionTriggered.value = triggered
    }

    fun setPendingImage(bitmap: Bitmap) {
        _pendingImage.value = bitmap
    }

    fun clearPendingImage() {
        _pendingImage.value = null
    }

    // ==================== Core Pipeline ====================

    private fun processRecording() {
        if (!_modelInitialized.value) {
            _statusText.value = "Model not ready yet. Please wait..."
            return
        }

        _isWorking.value = true
        _statusText.value = "Transcribing..."

        viewModelScope.launch(Dispatchers.IO) {
            try {
                // Step 1: Transcribe audio with Whisper
                val transcribedText = whisperEngine.transcribeFile(outputFileWav.absolutePath).trim()
                Log.d(TAG, "Transcribed: $transcribedText")

                // Delete recording immediately
                deleteRecordingFile()

                if (transcribedText.isEmpty()) {
                    withContext(Dispatchers.Main) {
                        _statusText.value = "Couldn't hear anything. Try again."
                        _isWorking.value = false
                    }
                    return@launch
                }

                // Step 2: Add user message to chat
                val currentImage = _pendingImage.value
                val userMessage = ChatMessage(
                    role = ChatMessage.Role.USER,
                    text = transcribedText,
                    image = currentImage
                )

                // Create model placeholder with stable id
                val modelMessageId = java.util.UUID.randomUUID().toString()
                val streamingPlaceholder = ChatMessage(
                    id = modelMessageId,
                    role = ChatMessage.Role.MODEL,
                    text = "",
                    isStreaming = true
                )

                withContext(Dispatchers.Main) {
                    _chatMessages.update { it + userMessage + streamingPlaceholder }
                    _statusText.value = "Thinking..."
                    _pendingImage.value = null
                }

                // Step 3: Run inference with batch TTS and stats tracking
                val responseBuilder = StringBuilder()
                val inferenceStartTime = System.currentTimeMillis()
                var firstTokenTime: Long? = null
                var tokenCount = 0

                // Batch TTS state: accumulate text and speak at sentence boundaries
                val ttsBatchBuffer = StringBuilder()
                var ttsUtteranceCounter = 0

                val resultListener: (String, Boolean) -> Unit = { partialResult, done ->
                    if (!done && partialResult.isNotEmpty()) {
                        // Track first token time
                        if (firstTokenTime == null) {
                            firstTokenTime = System.currentTimeMillis()
                        }
                        tokenCount++

                        responseBuilder.append(partialResult)
                        ttsBatchBuffer.append(partialResult)

                        // Update model message in UI
                        val currentTtft = firstTokenTime?.let { it - inferenceStartTime }
                        _chatMessages.update { messages ->
                            messages.map { msg ->
                                if (msg.id == modelMessageId) {
                                    msg.copy(
                                        text = responseBuilder.toString(),
                                        isStreaming = true,
                                        timeToFirstTokenMs = currentTtft,
                                        tokenCount = tokenCount
                                    )
                                } else msg
                            }
                        }

                        // Batch TTS: speak when we hit a sentence boundary or ~10+ words
                        val batchText = ttsBatchBuffer.toString()
                        val wordCount = batchText.trim().split("\\s+".toRegex()).size
                        val hasSentenceEnd = batchText.contains('.') ||
                                batchText.contains('?') ||
                                batchText.contains('!') ||
                                batchText.contains('\n')

                        if (hasSentenceEnd || wordCount >= 10) {
                            val textToSpeak = batchText.trim()
                            if (textToSpeak.isNotEmpty()) {
                                speakBatch(textToSpeak, "batch_${ttsUtteranceCounter++}")
                                ttsBatchBuffer.clear()
                            }
                        }
                    }

                    if (done) {
                        val totalTime = System.currentTimeMillis() - inferenceStartTime
                        val ttft = firstTokenTime?.let { it - inferenceStartTime }
                        val finalResponse = responseBuilder.toString().trim()

                        // Speak any remaining text in the buffer
                        val remainingText = ttsBatchBuffer.toString().trim()
                        if (remainingText.isNotEmpty()) {
                            speakBatch(remainingText, "batch_final_${ttsUtteranceCounter}")
                            ttsBatchBuffer.clear()
                        }

                        // Finalize the message with stats
                        _chatMessages.update { messages ->
                            messages.map { msg ->
                                if (msg.id == modelMessageId) {
                                    msg.copy(
                                        text = finalResponse.ifEmpty { "(no response)" },
                                        isStreaming = false,
                                        timeToFirstTokenMs = ttft,
                                        totalTimeMs = totalTime,
                                        tokenCount = tokenCount
                                    )
                                } else msg
                            }
                        }

                        viewModelScope.launch(Dispatchers.Main) {
                            _statusText.value = "Ready! Hold the mic and speak."
                            _isWorking.value = false
                        }
                    }
                }

                val onError: (String) -> Unit = { error ->
                    viewModelScope.launch(Dispatchers.Main) {
                        _chatMessages.update { messages ->
                            messages.map { msg ->
                                if (msg.id == modelMessageId) {
                                    msg.copy(
                                        text = "Error: $error",
                                        isStreaming = false
                                    )
                                } else msg
                            }
                        }
                        _statusText.value = "Error occurred. Try again."
                        _isWorking.value = false
                    }
                }

                if (currentImage != null) {
                    GemmaModelHelper.runImageInference(
                        imageBitmap = currentImage,
                        textPrompt = transcribedText,
                        context = context,
                        resultListener = resultListener,
                        onError = onError
                    )
                } else {
                    GemmaModelHelper.runInference(
                        input = transcribedText,
                        resultListener = resultListener,
                        onError = onError
                    )
                }

            } catch (e: Exception) {
                Log.e(TAG, "Error processing recording", e)
                deleteRecordingFile()
                withContext(Dispatchers.Main) {
                    _statusText.value = "Error: ${e.message}"
                    _isWorking.value = false
                }
            }
        }
    }

    // ==================== TTS ====================

    /**
     * Speak a batch of text as part of streaming output.
     * Uses QUEUE_ADD so batches play sequentially.
     */
    private fun speakBatch(text: String, utteranceId: String) {
        if (!ttsInitialized) return
        pendingUtterances.incrementAndGet()
        _isSpeaking.value = true
        textToSpeech.speak(text, TextToSpeech.QUEUE_ADD, null, utteranceId)
    }

    fun stopSpeaking() {
        if (ttsInitialized) {
            textToSpeech.stop()
        }
        pendingUtterances.set(0)
        _isSpeaking.value = false
    }

    // ==================== Conversation Management ====================

    fun stopGenerating() {
        GemmaModelHelper.cancelInference()
        stopSpeaking()
        _isWorking.value = false

        _chatMessages.update { messages ->
            messages.map { msg ->
                if (msg.isStreaming) msg.copy(isStreaming = false) else msg
            }
        }
    }

    fun clearConversation() {
        stopGenerating()
        _chatMessages.value = emptyList()
        GemmaModelHelper.resetConversation()
        _statusText.value = "Conversation cleared. Hold the mic and speak."
    }

    // ==================== Utility Methods ====================

    private fun deleteRecordingFile() {
        try {
            if (outputFileWav.exists()) {
                outputFileWav.delete()
                Log.d(TAG, "Recording file deleted")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to delete recording file", e)
        }
    }

    private fun getFilePath(fileName: String): String? {
        val outfile = File(context.filesDir, fileName)
        return outfile.absolutePath
    }

    private fun getAssetFilePath(assetName: String): String? {
        val file = File(context.cacheDir, assetName)
        if (!file.exists()) {
            try {
                context.assets.open(assetName).use { inputStream ->
                    FileOutputStream(file).use { outputStream ->
                        inputStream.copyTo(outputStream)
                    }
                }
            } catch (e: IOException) {
                Log.e(TAG, "Error copying asset", e)
                return null
            }
        }
        return file.absolutePath
    }

    // ==================== Lifecycle ====================

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            textToSpeech.language = Locale.US
            ttsInitialized = true

            textToSpeech.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    _isSpeaking.value = true
                }

                override fun onDone(utteranceId: String?) {
                    // Only set isSpeaking=false when ALL pending batches are done
                    val remaining = pendingUtterances.decrementAndGet()
                    if (remaining <= 0) {
                        pendingUtterances.set(0)
                        _isSpeaking.value = false
                    }
                }

                override fun onError(utteranceId: String?) {
                    val remaining = pendingUtterances.decrementAndGet()
                    if (remaining <= 0) {
                        pendingUtterances.set(0)
                        _isSpeaking.value = false
                    }
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?, errorCode: Int) {
                    val remaining = pendingUtterances.decrementAndGet()
                    if (remaining <= 0) {
                        pendingUtterances.set(0)
                        _isSpeaking.value = false
                    }
                }
            })

            Log.d(TAG, "TTS initialized successfully")
        } else {
            Log.e(TAG, "TTS initialization failed")
        }
    }

    override fun onCleared() {
        super.onCleared()

        if (ttsInitialized) {
            textToSpeech.stop()
            textToSpeech.shutdown()
        }

        GemmaModelHelper.cleanUp()
        deleteRecordingFile()

        Log.d(TAG, "ViewModel cleared")
    }

    companion object {
        private const val WHISPER_MODEL_PATH = "whisper_tiny_en_14.tflite"
        private const val VOCAB_PATH = "filters_vocab_en.bin"
        private const val GEMMA_MODEL_PATH = "/data/local/tmp/llm/gemma-3n-E2B-it-int4.litertlm"
        private const val RECORDING_FILE_WAV = "recording.wav"
    }
}