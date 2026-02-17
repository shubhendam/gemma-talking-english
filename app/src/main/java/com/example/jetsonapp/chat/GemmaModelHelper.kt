/*
 * GemmaModelHelper.kt
 * Helper object for managing the Gemma 3n E2B model via LiteRT-LM Kotlin API
 * Handles initialization, text inference, and multimodal (image+text) inference
 */
package com.example.jetsonapp.chat

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import com.google.ai.edge.litertlm.SamplerConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CancellationException

private const val TAG = "GemmaModelHelper"

data class GemmaModelInstance(
    val engine: Engine,
    var conversation: Conversation
)

typealias ResultListener = (partialResult: String, done: Boolean) -> Unit

/**
 * Helper object for managing Gemma 3n E2B model operations via LiteRT-LM
 */
object GemmaModelHelper {

    private var modelInstance: GemmaModelInstance? = null

    private val _isInitialized = MutableStateFlow(false)
    val isInitialized = _isInitialized.asStateFlow()

    private val _isInitializing = MutableStateFlow(false)
    val isInitializing = _isInitializing.asStateFlow()

    private const val DEFAULT_MAX_TOKENS = 4096
    private const val DEFAULT_TEMPERATURE = 0.7
    private const val DEFAULT_TOP_K = 40
    private const val DEFAULT_TOP_P = 0.95

    /**
     * Initialize the Gemma 3n E2B model with LiteRT-LM
     *
     * @param context Android context
     * @param modelPath Path to the .litertlm file (asset path or absolute device path)
     * @param fromAssets If true, copies from assets to cache first. If false, uses modelPath directly.
     * @param onDone Callback with empty string on success, or error message on failure
     */
    fun initialize(
        context: Context,
        modelPath: String,
        fromAssets: Boolean = false,
        onDone: (String) -> Unit
    ) {
        if (_isInitializing.value) {
            Log.w(TAG, "Already initializing...")
            return
        }

        _isInitializing.value = true
        Log.d(TAG, "Initializing Gemma 3n E2B model from: $modelPath (fromAssets=$fromAssets)")

        try {
            // Resolve the actual model file path
            val resolvedPath = if (fromAssets) {
                val cacheFile = copyAssetToCache(context, modelPath)
                cacheFile.absolutePath
            } else {
                // Direct device path - verify it exists
                val file = File(modelPath)
                if (!file.exists()) {
                    _isInitializing.value = false
                    onDone("Model file not found at: $modelPath")
                    return
                }
                modelPath
            }

            Log.d(TAG, "Resolved model path: $resolvedPath")

            val cacheDir = context.cacheDir.absolutePath
            Log.d(TAG, "Using cache directory: $cacheDir")

            // Configure engine with vision support for multimodal
            val engineConfig = EngineConfig(
                modelPath = resolvedPath,
                backend = Backend.CPU,
                visionBackend = Backend.GPU,
                maxNumTokens = DEFAULT_MAX_TOKENS,
                cacheDir = cacheDir
            )

            val engine = Engine(engineConfig)
            engine.initialize()
            Log.d(TAG, "Engine initialized successfully")

            // Create conversation with sampler config
            val conversationConfig = ConversationConfig(
                samplerConfig = SamplerConfig(
                    topK = DEFAULT_TOP_K,
                    topP = DEFAULT_TOP_P,
                    temperature = DEFAULT_TEMPERATURE
                )
            )

            val conversation = engine.createConversation(conversationConfig)
            Log.d(TAG, "Conversation created successfully")

            modelInstance = GemmaModelInstance(engine = engine, conversation = conversation)
            _isInitialized.value = true
            _isInitializing.value = false

            onDone("")

        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize model", e)
            _isInitializing.value = false
            _isInitialized.value = false
            onDone(e.message ?: "Unknown error during initialization")
        }
    }

    /**
     * Run text-only inference
     */
    fun runInference(
        input: String,
        resultListener: ResultListener,
        onError: (String) -> Unit
    ) {
        val instance = modelInstance
        if (instance == null) {
            onError("Model not initialized")
            return
        }

        Log.d(TAG, "Running text inference on: $input")

        val conversation = instance.conversation

        conversation.sendMessageAsync(
            Contents.of(listOf(Content.Text(input))),
            object : MessageCallback {
                override fun onMessage(message: Message) {
                    resultListener(message.toString(), false)
                }

                override fun onDone() {
                    Log.d(TAG, "Text inference complete")
                    resultListener("", true)
                }

                override fun onError(throwable: Throwable) {
                    if (throwable is CancellationException) {
                        Log.i(TAG, "Inference was cancelled")
                        resultListener("", true)
                    } else {
                        Log.e(TAG, "Inference error", throwable)
                        onError(throwable.message ?: "Unknown inference error")
                    }
                }
            }
        )
    }

    /**
     * Run multimodal inference with image + text
     */
    fun runImageInference(
        imageBitmap: Bitmap,
        textPrompt: String,
        context: Context,
        resultListener: ResultListener,
        onError: (String) -> Unit
    ) {
        val instance = modelInstance
        if (instance == null) {
            onError("Model not initialized")
            return
        }

        Log.d(TAG, "Running image inference with prompt: $textPrompt")

        try {
            // Save bitmap to temp file
            val tempImageFile = File(context.cacheDir, "temp_image_${System.currentTimeMillis()}.jpg")
            FileOutputStream(tempImageFile).use { out ->
                imageBitmap.compress(Bitmap.CompressFormat.JPEG, 90, out)
            }
            val imagePath = tempImageFile.absolutePath
            Log.d(TAG, "Temp image saved to: $imagePath")

            val conversation = instance.conversation

            val contents = Contents.of(listOf(
                Content.ImageFile(imagePath),
                Content.Text(textPrompt)
            ))

            conversation.sendMessageAsync(
                contents,
                object : MessageCallback {
                    override fun onMessage(message: Message) {
                        resultListener(message.toString(), false)
                    }

                    override fun onDone() {
                        Log.d(TAG, "Image inference complete")
                        resultListener("", true)
                        tempImageFile.delete()
                    }

                    override fun onError(throwable: Throwable) {
                        tempImageFile.delete()
                        if (throwable is CancellationException) {
                            Log.i(TAG, "Image inference was cancelled")
                            resultListener("", true)
                        } else {
                            Log.e(TAG, "Image inference error", throwable)
                            onError(throwable.message ?: "Unknown image inference error")
                        }
                    }
                }
            )

        } catch (e: Exception) {
            Log.e(TAG, "Error setting up image inference", e)
            onError(e.message ?: "Failed to process image")
        }
    }

    /**
     * Reset the conversation (clear chat history and KV cache)
     */
    fun resetConversation() {
        val instance = modelInstance ?: return

        try {
            Log.d(TAG, "Resetting conversation...")
            instance.conversation.close()

            val conversationConfig = ConversationConfig(
                samplerConfig = SamplerConfig(
                    topK = DEFAULT_TOP_K,
                    topP = DEFAULT_TOP_P,
                    temperature = DEFAULT_TEMPERATURE
                )
            )

            val newConversation = instance.engine.createConversation(conversationConfig)
            instance.conversation = newConversation
            Log.d(TAG, "Conversation reset complete")

        } catch (e: Exception) {
            Log.e(TAG, "Failed to reset conversation", e)
        }
    }

    fun cancelInference() {
        try {
            modelInstance?.conversation?.cancelProcess()
            Log.d(TAG, "Inference cancelled")
        } catch (e: Exception) {
            Log.e(TAG, "Error cancelling inference", e)
        }
    }

    fun cleanUp() {
        Log.d(TAG, "Cleaning up Gemma model resources...")

        try { modelInstance?.conversation?.close() } catch (e: Exception) {
            Log.e(TAG, "Error closing conversation", e)
        }
        try { modelInstance?.engine?.close() } catch (e: Exception) {
            Log.e(TAG, "Error closing engine", e)
        }

        modelInstance = null
        _isInitialized.value = false
        Log.d(TAG, "Cleanup complete")
    }

    fun isReady(): Boolean {
        return modelInstance != null && _isInitialized.value
    }

    private fun copyAssetToCache(context: Context, assetPath: String): File {
        val cacheFile = File(context.cacheDir, assetPath)

        if (cacheFile.exists() && cacheFile.length() > 0) {
            Log.d(TAG, "Model already cached at: ${cacheFile.absolutePath}")
            return cacheFile
        }

        cacheFile.parentFile?.mkdirs()

        Log.d(TAG, "Copying model from assets to cache...")
        context.assets.open(assetPath).use { input ->
            FileOutputStream(cacheFile).use { output ->
                input.copyTo(output)
            }
        }
        Log.d(TAG, "Model copied to: ${cacheFile.absolutePath}")
        return cacheFile
    }
}