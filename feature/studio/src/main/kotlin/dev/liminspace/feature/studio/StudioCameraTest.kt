package dev.liminspace.feature.studio

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.ImageAnalysis
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.lifecycle.awaitInstance
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.LiveData
import androidx.lifecycle.Observer
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.liminspace.engine.avatar.render.AvatarProcessor
import dev.liminspace.engine.avatar.render.AvatarRuntimeConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.concurrent.Executors

@Composable
internal fun StudioCameraTest(config: AvatarRuntimeConfig, onClose: () -> Unit) {
    val context = LocalContext.current
    var granted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED,
        )
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        granted = it
    }

    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(R.string.studio_camera_test_title)) },
        text = {
            if (granted) {
                CameraTestFrames(config)
            } else {
                Text(stringResource(R.string.studio_camera_test_permission))
            }
        },
        confirmButton = {
            if (!granted) {
                TextButton(onClick = { permission.launch(Manifest.permission.CAMERA) }) {
                    Text(stringResource(R.string.studio_camera_test_allow))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onClose) { Text(stringResource(R.string.studio_camera_test_close)) }
        },
    )
}

private data class TestFrame(val image: ImageBitmap, val faceTracked: Boolean, val modelFailed: Boolean)

@Composable
private fun CameraTestFrames(config: AvatarRuntimeConfig) {
    val context = LocalContext.current.applicationContext
    val owner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    var frame by remember { mutableStateOf<TestFrame?>(null) }
    var failure by remember { mutableStateOf(false) }
    LifecycleResumeEffect(config, owner) {
        frame = null
        failure = false
        val main = ContextCompat.getMainExecutor(context)
        val worker = Executors.newSingleThreadExecutor()
        var disposed = false // Read and written only on the main thread.
        var processor: AvatarProcessor? = null // Owned by worker.
        var nextFrameAt = 0L
        val analysis = ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
            .build()
        analysis.setAnalyzer(worker) { image ->
            try {
                val now = SystemClock.elapsedRealtime()
                if (now < nextFrameAt) return@setAnalyzer
                nextFrameAt = now + 83L
                val source = image.toBitmap()
                val result = try {
                    val active = processor ?: AvatarProcessor(context, 360, 640).also { processor = it }
                    val output = active.processBitmap(source, image.imageInfo.rotationDegrees, true, config)
                    TestFrame(
                        checkNotNull(output.bitmap.copy(Bitmap.Config.ARGB_8888, false)).asImageBitmap(),
                        output.faceTracked,
                        config.modelPath != null && !active.modelReady,
                    )
                } finally {
                    source.recycle()
                }
                main.execute { if (!disposed) frame = result }
            } catch (error: Exception) {
                Timber.w(error, "Studio camera test frame failed")
                main.execute { if (!disposed) failure = true }
            } finally {
                image.close()
            }
        }

        var cameraState: LiveData<CameraState>? = null
        var boundProvider: ProcessCameraProvider? = null
        val observer = Observer<CameraState> { state ->
            if (state.error != null) {
                Timber.w("Studio camera error: %d", state.error?.code)
                failure = true
            }
        }
        val bind = scope.launch {
            try {
                val cameraProvider = ProcessCameraProvider.awaitInstance(context)
                val camera = cameraProvider.bindToLifecycle(owner, CameraSelector.DEFAULT_FRONT_CAMERA, analysis)
                boundProvider = cameraProvider
                cameraState = camera.cameraInfo.cameraState.also { it.observe(owner, observer) }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Timber.w(error, "Could not open Studio camera test")
                failure = true
            }
        }

        onPauseOrDispose {
            disposed = true
            bind.cancel()
            cameraState?.removeObserver(observer)
            analysis.clearAnalyzer()
            boundProvider?.unbind(analysis)
            worker.execute { processor?.close() }
            worker.shutdown()
            frame = null
        }
    }

    val current = frame
    Column(
        verticalArrangement = Arrangement.spacedBy(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier.heightIn(max = 400.dp).aspectRatio(9f / 16f)
                .clip(MaterialTheme.shapes.medium).background(MaterialTheme.colorScheme.surfaceContainerHigh),
            contentAlignment = Alignment.Center,
        ) {
            when {
                current != null -> Image(current.image, contentDescription = null, modifier = Modifier.matchParentSize())
                !failure -> CircularProgressIndicator()
                else -> Text(
                    stringResource(R.string.studio_camera_test_failed),
                    modifier = Modifier.padding(12.dp),
                    textAlign = TextAlign.Center,
                )
            }
        }
        Text(
            text = stringResource(
                when {
                    failure && current != null -> R.string.studio_camera_test_failed
                    current?.modelFailed == true -> R.string.studio_avatar_preview_failed
                    current?.faceTracked == true -> R.string.studio_camera_test_tracking
                    current != null -> R.string.studio_camera_test_align
                    else -> R.string.studio_camera_test_hint
                },
            ),
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.bodySmall,
        )
    }
}
