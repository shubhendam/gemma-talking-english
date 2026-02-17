/*
 * ChatMessage.kt
 * Data class representing a single message in the conversation
 */
package com.example.jetsonapp.chat

import android.graphics.Bitmap
import java.util.UUID

/**
 * Represents a single message in the chat conversation
 */
data class ChatMessage(
    val id: String = UUID.randomUUID().toString(),
    val role: Role,
    val text: String,
    val image: Bitmap? = null,
    val timestamp: Long = System.currentTimeMillis(),
    val isStreaming: Boolean = false
) {
    enum class Role {
        USER,
        MODEL,
        SYSTEM
    }
}