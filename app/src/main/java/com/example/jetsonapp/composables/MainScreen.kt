/*
 * MainScreen.kt
 * Main UI composable for the on-device conversational AI
 * Chat-style UI with voice input, image capture, streaming responses, and inference stats
 */
package com.example.jetsonapp.composables

import android.Manifest
import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.util.Log
import android.util.Size
import android.view.MotionEvent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraControl
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.lifecycle.awaitInstance
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.FlipCameraAndroid
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetState
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.jetsonapp.JetsonViewModel
import com.example.jetsonapp.R
import com.example.jetsonapp.chat.ChatMessage
import com.example.jetsonapp.utils.CameraUtil.checkFrontCamera
import com.google.accompanist.permissions.ExperimentalPermissionsApi
import com.google.accompanist.permissions.rememberPermissionState
import com.google.accompanist.permissions.shouldShowRationale
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.Executors

@OptIn(
    ExperimentalPermissionsApi::class,
    ExperimentalMaterial3Api::class
)
@Composable
fun MainScreen(jetsonViewModel: JetsonViewModel = hiltViewModel()) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val isWorking by jetsonViewModel.isWorking.collectAsStateWithLifecycle()
    val microphoneIsRecording by jetsonViewModel.microphoneIsRecording.collectAsStateWithLifecycle()
    val isSpeaking by jetsonViewModel.isSpeaking.collectAsStateWithLifecycle()
    val chatMessages by jetsonViewModel.chatMessages.collectAsStateWithLifecycle()
    val statusText by jetsonViewModel.statusText.collectAsStateWithLifecycle()
    val modelInitialized by jetsonViewModel.modelInitialized.collectAsStateWithLifecycle()
    val cameraFunctionTriggered by jetsonViewModel.cameraFunctionTriggered.collectAsStateWithLifecycle()
    val pendingImage by jetsonViewModel.pendingImage.collectAsStateWithLifecycle()

    var showCameraBottomSheet by remember { mutableStateOf(false) }
    val cameraSheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    val listState = rememberLazyListState()

    // Auto-scroll to bottom
    LaunchedEffect(chatMessages.size, chatMessages.lastOrNull()?.text) {
        if (chatMessages.isNotEmpty()) {
            listState.animateScrollToItem(chatMessages.size - 1)
        }
    }

    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { permissionGranted ->
        if (permissionGranted) {
            showCameraBottomSheet = true
        } else {
            Toast.makeText(context, "Camera permission required", Toast.LENGTH_SHORT).show()
        }
    }

    LaunchedEffect(cameraFunctionTriggered) {
        if (cameraFunctionTriggered) {
            when (PackageManager.PERMISSION_GRANTED) {
                ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) -> {
                    showCameraBottomSheet = true
                }
                else -> {
                    cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                }
            }
        }
    }

    var hasFrontCamera by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        checkFrontCamera(context = context, callback = { hasFrontCamera = it })
    }

    val audioPermission = rememberPermissionState(Manifest.permission.RECORD_AUDIO)
    val audioPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { permissionGranted ->
        if (permissionGranted) {
            jetsonViewModel.stopRecordingWav()
            jetsonViewModel.updateMicrophoneIsRecording(false)
        } else {
            if (audioPermission.status.shouldShowRationale) {
                Toast.makeText(context, "Microphone permission is required", Toast.LENGTH_LONG).show()
            }
        }
    }

    val micDisabled = isWorking || isSpeaking || !modelInitialized

    // Main UI
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(top = 36.dp, bottom = 16.dp)
            .background(Color(0xFFF5F5F5))
    ) {
        // Title bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color.White)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "Gemma Talk Offline",
                color = Color.Black,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold
            )

            IconButton(
                onClick = { jetsonViewModel.clearConversation() },
                modifier = Modifier.size(36.dp)
            ) {
                Icon(
                    Icons.Rounded.DeleteSweep,
                    contentDescription = "Clear conversation",
                    tint = Color.Gray
                )
            }
        }

        // Status text
        Text(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color.White)
                .padding(horizontal = 16.dp, vertical = 4.dp),
            text = statusText,
            color = Color.Gray,
            fontSize = 13.sp,
            textAlign = TextAlign.Center
        )

        Spacer(modifier = Modifier.height(4.dp))

        // Chat messages area
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .padding(horizontal = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            item { Spacer(modifier = Modifier.height(8.dp)) }

            items(chatMessages, key = { it.id }) { message ->
                ChatBubble(message = message)
            }

            item { Spacer(modifier = Modifier.height(8.dp)) }
        }

        // Pending image preview
        if (pendingImage != null) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(60.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .border(1.dp, Color.Gray, RoundedCornerShape(8.dp))
                ) {
                    Image(
                        bitmap = pendingImage!!.asImageBitmap(),
                        contentDescription = "Pending image",
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Crop
                    )
                }

                Spacer(modifier = Modifier.width(8.dp))

                Text(
                    text = "Image attached. Speak your question.",
                    color = Color.DarkGray,
                    fontSize = 13.sp,
                    modifier = Modifier.weight(1f)
                )

                IconButton(
                    onClick = { jetsonViewModel.clearPendingImage() },
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(
                        Icons.Rounded.Close,
                        contentDescription = "Remove image",
                        tint = Color.Gray,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }

        // Bottom control row
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color.White)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            // Camera button
            IconButton(
                onClick = {
                    if (modelInitialized && !isWorking) {
                        jetsonViewModel.triggerCamera()
                    }
                },
                modifier = Modifier.size(44.dp),
                enabled = modelInitialized && !isWorking
            ) {
                Icon(
                    Icons.Rounded.CameraAlt,
                    contentDescription = "Take photo",
                    tint = if (modelInitialized && !isWorking) Color.DarkGray else Color.LightGray,
                    modifier = Modifier.size(28.dp)
                )
            }

            // RAM usage indicator - next to camera button
            RamUsageIndicator(modifier = Modifier.padding(horizontal = 8.dp))

            Spacer(modifier = Modifier.width(8.dp))

            // Stop button
            IconButton(
                onClick = { jetsonViewModel.stopGenerating() },
                modifier = Modifier.size(44.dp)
            ) {
                Icon(
                    Icons.Rounded.Stop,
                    contentDescription = "Stop",
                    tint = Color.Black,
                    modifier = Modifier.size(32.dp)
                )
            }

            Spacer(modifier = Modifier.width(16.dp))

            // Microphone button
            if (isWorking) {
                Box(
                    modifier = Modifier.size(56.dp),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator(
                        color = Color(0xFF2196F3),
                        strokeWidth = 3.dp,
                        modifier = Modifier.size(40.dp)
                    )
                }
            } else {
                Box(
                    modifier = Modifier
                        .size(56.dp)
                        .clip(CircleShape)
                        .background(
                            if (microphoneIsRecording) Color(0xFFE53935)
                            else if (micDisabled) Color.LightGray
                            else Color(0xFF2196F3)
                        )
                        .pointerInteropFilter {
                            if (micDisabled) {
                                if (it.action == MotionEvent.ACTION_DOWN) {
                                    val msg = when {
                                        !modelInitialized -> "Model still loading..."
                                        isSpeaking -> "Wait until I finish speaking..."
                                        isWorking -> "Still processing..."
                                        else -> "Not ready"
                                    }
                                    Toast
                                        .makeText(context, msg, Toast.LENGTH_SHORT)
                                        .show()
                                }
                                return@pointerInteropFilter true
                            }

                            when (it.action) {
                                MotionEvent.ACTION_UP -> {
                                    audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                }

                                else -> {
                                    jetsonViewModel.stopSpeaking()
                                    jetsonViewModel.startRecordingWav()
                                    jetsonViewModel.updateMicrophoneIsRecording(true)
                                }
                            }
                            true
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Image(
                        painter = painterResource(id = R.drawable.baseline_mic_24),
                        contentDescription = "Hold to speak",
                        modifier = Modifier.size(28.dp),
                        contentScale = ContentScale.Fit,
                        colorFilter = ColorFilter.tint(Color.White)
                    )
                }
            }
        }
    }

    // Camera Bottom Sheet
    if (showCameraBottomSheet) {
        CameraBottomSheet(
            sheetState = cameraSheetState,
            hasFrontCamera = hasFrontCamera,
            onDismiss = {
                showCameraBottomSheet = false
                jetsonViewModel.updateCameraFunctionTriggered(false)
            },
            onPhotoTaken = { bitmap ->
                scope.launch {
                    cameraSheetState.hide()
                    showCameraBottomSheet = false
                    jetsonViewModel.updateCameraFunctionTriggered(false)
                    jetsonViewModel.setPendingImage(bitmap)
                    Toast.makeText(context, "Photo captured! Now speak your question.", Toast.LENGTH_SHORT).show()
                }
            }
        )
    }
}

/**
 * Chat bubble with inference stats shown below model messages
 */
@Composable
fun ChatBubble(message: ChatMessage) {
    val isUser = message.role == ChatMessage.Role.USER
    val screenWidth = LocalConfiguration.current.screenWidthDp.dp

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = if (isUser) Alignment.End else Alignment.Start
    ) {
        // The bubble itself
        Column(
            modifier = Modifier
                .widthIn(max = screenWidth * 0.8f)
                .clip(
                    RoundedCornerShape(
                        topStart = 16.dp,
                        topEnd = 16.dp,
                        bottomStart = if (isUser) 16.dp else 4.dp,
                        bottomEnd = if (isUser) 4.dp else 16.dp
                    )
                )
                .background(
                    if (isUser) Color(0xFF2196F3) else Color.White
                )
                .padding(12.dp)
        ) {
            // Attached image
            if (message.image != null) {
                Image(
                    bitmap = message.image.asImageBitmap(),
                    contentDescription = "Attached image",
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(160.dp)
                        .clip(RoundedCornerShape(8.dp)),
                    contentScale = ContentScale.Crop
                )
                Spacer(modifier = Modifier.height(8.dp))
            }

            // Message text
            if (message.text.isNotEmpty()) {
                Text(
                    text = message.text,
                    color = if (isUser) Color.White else Color.Black,
                    fontSize = 15.sp,
                    lineHeight = 20.sp
                )
            }

            // Streaming indicator
            if (message.isStreaming) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "●●●",
                    color = if (isUser) Color.White.copy(alpha = 0.7f) else Color.Gray,
                    fontSize = 12.sp,
                    fontStyle = FontStyle.Italic
                )
            }
        }

        // Inference stats below model messages (only when done streaming)
        if (!isUser && !message.isStreaming && message.timeToFirstTokenMs != null) {
            Row(
                modifier = Modifier
                    .padding(start = 8.dp, top = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // Time to first token
                Text(
                    text = "TTFT: ${message.timeToFirstTokenMs}ms",
                    color = Color.Gray,
                    fontSize = 10.sp
                )

                // Total time
                if (message.totalTimeMs != null) {
                    Text(
                        text = "Total: ${formatTime(message.totalTimeMs)}",
                        color = Color.Gray,
                        fontSize = 10.sp
                    )
                }

                // Token count and speed
                if (message.tokenCount != null && message.totalTimeMs != null && message.totalTimeMs > 0) {
                    val tokensPerSec = message.tokenCount * 1000.0 / message.totalTimeMs
                    Text(
                        text = "${message.tokenCount} tokens (${String.format("%.1f", tokensPerSec)} t/s)",
                        color = Color.Gray,
                        fontSize = 10.sp
                    )
                }
            }
        }
    }
}

/**
 * Format milliseconds into a readable string
 */
private fun formatTime(ms: Long): String {
    return when {
        ms < 1000 -> "${ms}ms"
        ms < 60000 -> String.format("%.1fs", ms / 1000.0)
        else -> {
            val minutes = ms / 60000
            val seconds = (ms % 60000) / 1000.0
            String.format("%dm %.0fs", minutes, seconds)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CameraBottomSheet(
    sheetState: SheetState,
    hasFrontCamera: Boolean,
    onDismiss: () -> Unit,
    onPhotoTaken: (Bitmap) -> Unit
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val previewUseCase = remember { androidx.camera.core.Preview.Builder().build() }
    val imageCaptureUseCase = remember {
        val preferredSize = Size(512, 512)
        val resolutionStrategy = ResolutionStrategy(
            preferredSize,
            ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
        )
        val resolutionSelector = ResolutionSelector.Builder()
            .setResolutionStrategy(resolutionStrategy)
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
            .build()
        ImageCapture.Builder().setResolutionSelector(resolutionSelector).build()
    }

    var cameraProvider by remember { mutableStateOf<ProcessCameraProvider?>(null) }
    var cameraControl by remember { mutableStateOf<CameraControl?>(null) }
    var cameraSide by remember { mutableIntStateOf(CameraSelector.LENS_FACING_BACK) }
    val executor = remember { Executors.newSingleThreadExecutor() }

    fun rebindCameraProvider() {
        cameraProvider?.let { provider ->
            val cameraSelector = CameraSelector.Builder()
                .requireLensFacing(cameraSide)
                .build()
            try {
                provider.unbindAll()
                val camera = provider.bindToLifecycle(
                    lifecycleOwner,
                    cameraSelector,
                    previewUseCase,
                    imageCaptureUseCase
                )
                cameraControl = camera.cameraControl
            } catch (e: Exception) {
                Log.e("CameraBottomSheet", "Failed to bind camera", e)
            }
        }
    }

    LaunchedEffect(Unit) {
        cameraProvider = ProcessCameraProvider.awaitInstance(context)
        rebindCameraProvider()
    }

    LaunchedEffect(cameraSide) {
        rebindCameraProvider()
    }

    DisposableEffect(Unit) {
        onDispose {
            cameraProvider?.unbindAll()
            if (!executor.isShutdown) {
                executor.shutdown()
            }
        }
    }

    ModalBottomSheet(
        sheetState = sheetState,
        onDismissRequest = onDismiss
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    PreviewView(ctx).also {
                        previewUseCase.surfaceProvider = it.surfaceProvider
                        rebindCameraProvider()
                    }
                },
            )

            IconButton(
                onClick = {
                    scope.launch {
                        sheetState.hide()
                        onDismiss()
                    }
                },
                colors = IconButtonDefaults.iconButtonColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant,
                ),
                modifier = Modifier
                    .offset(x = (-8).dp, y = 8.dp)
                    .align(Alignment.TopEnd)
            ) {
                Icon(
                    Icons.Rounded.Close,
                    contentDescription = "Close camera",
                    tint = MaterialTheme.colorScheme.primary
                )
            }

            IconButton(
                colors = IconButtonDefaults.iconButtonColors(
                    containerColor = MaterialTheme.colorScheme.primary,
                ),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 32.dp)
                    .size(64.dp)
                    .border(2.dp, MaterialTheme.colorScheme.onPrimary, CircleShape),
                onClick = {
                    val callback = object : ImageCapture.OnImageCapturedCallback() {
                        override fun onCaptureSuccess(image: ImageProxy) {
                            try {
                                var bitmap = image.toBitmap()
                                val rotation = image.imageInfo.rotationDegrees
                                bitmap = if (rotation != 0) {
                                    val matrix = Matrix().apply {
                                        postRotate(rotation.toFloat())
                                    }
                                    Bitmap.createBitmap(
                                        bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true
                                    )
                                } else bitmap
                                onPhotoTaken(bitmap)
                            } catch (e: Exception) {
                                Log.e("CameraBottomSheet", "Failed to process image", e)
                            } finally {
                                image.close()
                            }
                        }
                    }
                    imageCaptureUseCase.takePicture(executor, callback)
                },
            ) {
                Icon(
                    Icons.Rounded.PhotoCamera,
                    contentDescription = "Capture photo",
                    tint = MaterialTheme.colorScheme.onPrimary,
                    modifier = Modifier.size(36.dp)
                )
            }

            if (hasFrontCamera) {
                IconButton(
                    colors = IconButtonDefaults.iconButtonColors(
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                    ),
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(bottom = 40.dp, end = 32.dp)
                        .size(48.dp),
                    onClick = {
                        cameraSide = if (cameraSide == CameraSelector.LENS_FACING_BACK) {
                            CameraSelector.LENS_FACING_FRONT
                        } else {
                            CameraSelector.LENS_FACING_BACK
                        }
                    },
                ) {
                    Icon(
                        Icons.Rounded.FlipCameraAndroid,
                        contentDescription = "Flip camera",
                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.size(24.dp)
                    )
                }
            }
        }
    }
}

@Composable
fun RamUsageIndicator(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var ramInfo by remember { mutableStateOf("0/0 MB") }

    LaunchedEffect(Unit) {
        while (true) {
            val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val memoryInfo = ActivityManager.MemoryInfo()
            activityManager.getMemoryInfo(memoryInfo)

            val usedMemoryInMB = (memoryInfo.totalMem - memoryInfo.availMem) / (1024 * 1024)
            val totalMemoryInMB = memoryInfo.totalMem / (1024 * 1024)

            ramInfo = "${usedMemoryInMB}/${totalMemoryInMB} MB"
            delay(1000)
        }
    }

    Text(
        text = ramInfo,
        color = Color.DarkGray,
        fontSize = 11.sp,
        fontWeight = FontWeight.Bold,
        modifier = modifier
            .background(Color(0xFFE0E0E0), RoundedCornerShape(4.dp))
            .padding(horizontal = 6.dp, vertical = 2.dp)
    )
}