package dev.liminspace.engine.vcam.xposed

import android.app.AndroidAppHelper
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.Camera
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.SparseArray
import android.view.Surface
import android.view.SurfaceHolder
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.util.Collections
import java.util.WeakHashMap

/**
 * Installs the camera interception layer. Camera2 (and therefore CameraX) is
 * handled by rewriting capture-session outputs: the real camera is pointed at
 * private YUV sinks for face tracking, while the app's original preview /
 * encoder / photo surfaces are repainted from the avatar renderer. Camera1 is
 * handled through preview-texture replacement and preview callbacks.
 *
 * When the feature is disabled (`liminspace.vcam.enabled != 1`) every hook
 * returns immediately, so installing this in scope has no runtime cost beyond
 * a cached getprop.
 */
internal object CameraHooks {

    private const val TAG = "LiminSpaceVcam"
    private const val TRACKING_WIDTH = 640
    private const val TRACKING_HEIGHT = 480

    private val installed = Collections.synchronizedSet(HashSet<ClassLoader>())
    private val frameThread = HandlerThread("liminspace-vcam-camera").apply { start() }
    private val frameHandler = Handler(frameThread.looper)

    private val sinkLock = Any()
    private val sessions = LinkedHashSet<Camera2Session>()

    private class Camera2Session(
        val device: CameraDevice,
        val sink: ImageReader,
        val targets: Set<Surface>,
        val jpegTargets: Set<Surface>,
        val stream: VcamBridge.Stream,
        val rotation: Int,
    )

    private const val REWRITTEN_SESSION = "liminspace.captureSession"

    fun install(classLoader: ClassLoader) {
        if (!installed.add(classLoader)) return
        runCatching { ImageReaderRegistry.install(classLoader) }
            .onFailure { Log.w(TAG, "ImageReader hooks failed", it) }
        runCatching { installCamera2(classLoader) }
            .onFailure { Log.w(TAG, "Camera2 hooks failed", it) }
        runCatching { installCamera1(classLoader) }
            .onFailure { Log.w(TAG, "Camera1 hooks failed", it) }
    }

    // ------------------------------------------------------------- Camera2

    private fun installCamera2(classLoader: ClassLoader) {
        // Camera2 resolves each request target against the rewritten session.
        // Translate only for that lookup, keeping the app's original request and callbacks.
        XposedHelpers.findAndHookMethod(
            CaptureRequest::class.java, "convertSurfaceToStreamId", SparseArray::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val outputs = param.args[0] as? SparseArray<*> ?: return
                    val replacement = synchronized(sinkLock) {
                        sessions.firstOrNull { session ->
                            (0 until outputs.size()).any { i ->
                                (outputs.valueAt(i) as? OutputConfiguration)?.surface === session.sink.surface
                            }
                        }?.let { it.sink.surface to it.targets }
                    } ?: return
                    val request = param.thisObject as CaptureRequest
                    val lock = XposedHelpers.getObjectField(request, "mSurfacesLock")
                    synchronized(lock) {
                        @Suppress("UNCHECKED_CAST")
                        val targets = XposedHelpers.getObjectField(request, "mSurfaceSet") as MutableSet<Surface>
                        if (targets.none { it in replacement.second }) return
                        val original = targets.toList()
                        try {
                            targets.clear()
                            targets.addAll(original.map { if (it in replacement.second) replacement.first else it })
                            param.result = XposedBridge.invokeOriginalMethod(param.method, request, param.args)
                        } catch (e: java.lang.reflect.InvocationTargetException) {
                            param.throwable = e.targetException
                        } finally {
                            targets.clear()
                            targets.addAll(original)
                        }
                    }
                }
            },
        )
        val createList = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val outputs = param.args.getOrNull(0) as? List<*> ?: return
                val device = param.thisObject as? CameraDevice ?: return
                val callback = param.args[1] as? CameraCaptureSession.StateCallback ?: return
                if (callback is SessionCallback) return
                val byConfiguration = param.method.name == "createCaptureSessionByOutputConfigurations"
                val configurations = if (byConfiguration) outputs.filterIsInstance<OutputConfiguration>() else emptyList()
                if (byConfiguration && configurations.size != outputs.size) return
                val surfaces = if (byConfiguration) sessionSurfaces(configurations) ?: return else outputs.filterIsInstance<Surface>()
                if (surfaces.size != outputs.size) return
                val session = prepareSession(device, surfaces) ?: return
                try {
                    param.args[0] = if (byConfiguration) replaceConfigurations(configurations, session)
                        else surfaces.map { session.replace(it) }.distinct()
                    param.args[1] = SessionCallback(session, callback)
                    registerSession(param, session)
                } catch (error: Exception) {
                    session.sink.close()
                    VcamBridge.close(session.stream)
                    Log.w(TAG, "Cannot rewrite Camera2 outputs", error)
                }
            }

            override fun afterHookedMethod(param: MethodHookParam) = cleanupFailedSession(param)
        }
        XposedHelpers.findAndHookMethod(
            "android.hardware.camera2.impl.CameraDeviceImpl",
            classLoader,
            "createCaptureSession",
            List::class.java,
            android.hardware.camera2.CameraCaptureSession.StateCallback::class.java,
            Handler::class.java,
            createList,
        )
        runCatching {
            XposedHelpers.findAndHookMethod(
                "android.hardware.camera2.impl.CameraDeviceImpl", classLoader,
                "createCaptureSessionByOutputConfigurations", List::class.java,
                CameraCaptureSession.StateCallback::class.java, Handler::class.java, createList,
            )
        }.onFailure { Log.w(TAG, "Legacy Camera2 output-configuration hook unavailable", it) }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val createConfig = object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val config = param.args.getOrNull(0) as? SessionConfiguration ?: return
                    val device = param.thisObject as? CameraDevice ?: return
                    if (config.stateCallback is SessionCallback || config.sessionType != SessionConfiguration.SESSION_REGULAR ||
                        config.inputConfiguration != null
                    ) return
                    val surfaces = sessionSurfaces(config.outputConfigurations) ?: return
                    val session = prepareSession(device, surfaces) ?: return
                    val rewritten = runCatching {
                        SessionConfiguration(config.sessionType, replaceConfigurations(config.outputConfigurations, session),
                            config.executor, SessionCallback(session, config.stateCallback)).apply {
                            config.sessionParameters?.let { setSessionParameters(it) }
                        }
                    }.getOrElse {
                        session.sink.close()
                        VcamBridge.close(session.stream)
                        Log.w(TAG, "Cannot rebuild SessionConfiguration", it)
                        return
                    }
                    registerSession(param, session)
                    param.args[0] = rewritten
                }

                override fun afterHookedMethod(param: MethodHookParam) = cleanupFailedSession(param)
            }
            XposedHelpers.findAndHookMethod(
                "android.hardware.camera2.impl.CameraDeviceImpl",
                classLoader,
                "createCaptureSession",
                SessionConfiguration::class.java,
                createConfig,
            )
        }

        XposedHelpers.findAndHookMethod(
            "android.hardware.camera2.impl.CameraDeviceImpl",
            classLoader,
            "close",
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val device = param.thisObject as? CameraDevice ?: return
                    cleanupDevice(device)
                }
            },
        )

        val openHook = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val context = AndroidAppHelper.currentApplication() ?: return
                VcamBridge.setContext(context)
                if (VcamBridge.isEnabled()) VcamBridge.ensureStarted()
            }
        }
        runCatching {
            XposedHelpers.findAndHookMethod(
                CameraManager::class.java, "openCamera",
                String::class.java,
                android.hardware.camera2.CameraDevice.StateCallback::class.java,
                Handler::class.java,
                openHook,
            )
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching {
                XposedHelpers.findAndHookMethod(
                    CameraManager::class.java, "openCamera",
                    String::class.java,
                    java.util.concurrent.Executor::class.java,
                    android.hardware.camera2.CameraDevice.StateCallback::class.java,
                    openHook,
                )
            }
        }

        // JPEG stills from Camera2/CameraX are ImageReader images. The camera
        // wrote a real photo into the buffer; replace it with the last rendered
        // frame when the app asks for its planes.
        runCatching {
            XposedHelpers.findAndHookMethod(
                "android.media.ImageReader\$SurfaceImage",
                classLoader,
                "getPlanes",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val image = param.thisObject as? Image ?: return
                        if (image.format != ImageFormat.JPEG) return
                        if (!VcamBridge.isEnabled()) return
                        val reader = runCatching { XposedHelpers.callMethod(image, "getReader") as ImageReader }.getOrNull()
                            ?: return
                        val surface = reader.surface
                        val stream = synchronized(sinkLock) {
                            sessions.lastOrNull { surface in it.jpegTargets }?.stream
                        } ?: return
                        val plane = (param.result as? Array<*>)?.firstOrNull() as? Image.Plane ?: return
                        VcamBridge.injectJpegInto(stream, plane.buffer)
                    }
                },
            )
        }.onFailure { Log.w(TAG, "JPEG injection hook failed", it) }
    }

    private fun sessionSurfaces(configurations: List<OutputConfiguration>): List<Surface>? {
        return configurations.map { output ->
            if (output.surfaces.size != 1 ||
                runCatching { XposedHelpers.callMethod(output, "isForPhysicalCamera") }.getOrNull() != false
            ) {
                Log.d(TAG, "Camera2 output left untouched: shared, deferred or physical configuration")
                return null
            }
            output.surface ?: return null
        }
    }

    private fun Camera2Session.replace(surface: Surface): Surface = if (surface in targets) sink.surface else surface

    private fun replaceConfigurations(configurations: List<OutputConfiguration>, session: Camera2Session) =
        configurations.map { output ->
            if (output.surface in session.targets) OutputConfiguration(session.sink.surface) else output
        }.distinctBy { it.surface }

    private fun registerSession(param: XC_MethodHook.MethodHookParam, session: Camera2Session) {
        param.setObjectExtra(REWRITTEN_SESSION, session)
        synchronized(sinkLock) { sessions.add(session) }
    }

    private fun cleanupFailedSession(param: XC_MethodHook.MethodHookParam) {
        if (!param.hasThrowable()) return
        val session = param.getObjectExtra(REWRITTEN_SESSION) as? Camera2Session ?: return
        cleanupSession(session)
    }

    private class SessionCallback(
        private val owner: Camera2Session,
        private val delegate: CameraCaptureSession.StateCallback,
    ) : CameraCaptureSession.StateCallback() {
        override fun onConfigured(session: CameraCaptureSession) {
            synchronized(sinkLock) {
                if (owner in sessions) {
                    // The host has already rotated the camera buffer into an
                    // upright composed frame. Applying sensor rotation here
                    // would rotate Telegram's preview a second time.
                    VirtualSurfaceRenderer.setTargets(owner.stream, owner.targets.toList())
                }
            }
            delegate.onConfigured(session)
        }

        override fun onActive(session: CameraCaptureSession) = delegate.onActive(session)

        override fun onReady(session: CameraCaptureSession) = delegate.onReady(session)
        override fun onCaptureQueueEmpty(session: CameraCaptureSession) = delegate.onCaptureQueueEmpty(session)
        override fun onSurfacePrepared(session: CameraCaptureSession, surface: Surface) = delegate.onSurfacePrepared(session, surface)

        override fun onConfigureFailed(session: CameraCaptureSession) {
            cleanupSession(owner)
            delegate.onConfigureFailed(session)
        }

        override fun onClosed(session: CameraCaptureSession) {
            cleanupSession(owner)
            delegate.onClosed(session)
        }
    }

    private fun prepareSession(device: CameraDevice, outputs: List<Surface>): Camera2Session? {
        val targets = outputs.filter { it.isValid && !ImageReaderRegistry.isAppReaderSurface(it) }.toSet()
        if (targets.isEmpty()) return null
        val context = AndroidAppHelper.currentApplication() ?: return null
        VcamBridge.setContext(context)
        if (!VcamBridge.isEnabled()) return null
        val cameraId = runCatching { device.id }.getOrNull() ?: return null
        val characteristics = runCatching {
            (context.getSystemService(Context.CAMERA_SERVICE) as CameraManager)
                .getCameraCharacteristics(cameraId)
        }.getOrNull() ?: return null
        val rotation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: return null
        val front = characteristics.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
        val size = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(ImageFormat.YUV_420_888)
            ?.filter { it.width in 2..TRACKING_WIDTH && it.height in 2..TRACKING_HEIGHT &&
                it.width % 2 == 0 && it.height % 2 == 0 }
            ?.maxByOrNull { it.width * it.height } ?: return null
        val stream = VcamBridge.openStream(1_000L) ?: return null
        val sink = createSink(size.width, size.height, rotation, front, stream) ?: run {
            VcamBridge.close(stream)
            return null
        }
        Log.i(
            TAG,
            "Camera2: id=$cameraId, stream=${stream.id}, targets=${targets.size}, input=$size, rotation=$rotation, front=$front",
        )
        val jpegTargets = outputs.filter { ImageReaderRegistry.formatForSurface(it) == ImageFormat.JPEG }.toSet()
        return Camera2Session(device, sink, targets, jpegTargets, stream, rotation)
    }

    private fun createSink(width: Int, height: Int, rotation: Int, front: Boolean, stream: VcamBridge.Stream): ImageReader? {
        return try {
            val reader = ImageReaderRegistry.newInternalReader(
                width,
                height,
                ImageFormat.YUV_420_888,
                3,
            )
            reader.setOnImageAvailableListener({ source ->
                val image = runCatching { source.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
                VcamBridge.submitImage(stream, image, rotation, front)
            }, frameHandler)
            reader
        } catch (t: Throwable) {
            Log.w(TAG, "createSink failed", t)
            null
        }
    }

    private fun cleanupSession(session: Camera2Session) {
        synchronized(sinkLock) {
            if (!sessions.remove(session)) return
            VirtualSurfaceRenderer.setTargets(session.stream, emptyList())
        }
        session.sink.close()
        VcamBridge.close(session.stream)
    }

    private fun cleanupDevice(device: CameraDevice) {
        val remaining = synchronized(sinkLock) { sessions.filter { it.device === device } }
        remaining.forEach(::cleanupSession)
    }

    // ------------------------------------------------------------- Camera1

    private val camera1State = WeakHashMap<Camera, Camera1Session>()

    private class Camera1Session(
        val rotation: Int,
        val front: Boolean,
    ) {
        var fakeTexture: SurfaceTexture? = null
        var target: Surface? = null
        var ownsTarget = false
        var originalTexture: SurfaceTexture? = null
        var callbackInstalled = false
        var appCallback: Camera.PreviewCallback? = null
        @Volatile var previewFrame: LegacyPreviewFrame? = null
        @Volatile var stream: VcamBridge.Stream? = null
        @Volatile var displayOrientation: Int? = null
    }

    private fun installCamera1(classLoader: ClassLoader) {
        XposedHelpers.findAndHookMethod(
            Camera::class.java, "open", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val camera = param.result as? Camera ?: return
                    val defaultId = (0 until Camera.getNumberOfCameras()).firstOrNull { id ->
                        val info = Camera.CameraInfo()
                        Camera.getCameraInfo(id, info)
                        info.facing == Camera.CameraInfo.CAMERA_FACING_BACK
                    } ?: return
                    registerCamera(camera, defaultId)
                }
            },
        )
        XposedHelpers.findAndHookMethod(
            Camera::class.java, "open", Int::class.javaPrimitiveType,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val camera = param.result as? Camera ?: return
                    registerCamera(camera, param.args[0] as? Int ?: 0)
                }
            },
        )

        XposedHelpers.findAndHookMethod(
            Camera::class.java, "setPreviewTexture", SurfaceTexture::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (Camera1Guard.internal) return
                    val camera = param.thisObject as? Camera ?: return
                    val state = camera1State(camera) ?: return
                    val original = param.args[0] as? SurfaceTexture
                    if (original != null && state.fakeTexture === original) {
                        param.setObjectExtra("liminspace.keepPreview", true)
                        return
                    }
                    if (original == null || !canVirtualize()) return
                    val fake = SurfaceTexture(false)
                    param.setObjectExtra("liminspace.preview", PreviewTarget(fake, Surface(original), original))
                    param.args[0] = fake
                }

                override fun afterHookedMethod(param: MethodHookParam) = finishPreviewTarget(param)
            },
        )

        XposedHelpers.findAndHookMethod(
            Camera::class.java, "setPreviewDisplay", SurfaceHolder::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (Camera1Guard.internal) return
                    val camera = param.thisObject as? Camera ?: return
                    val holder = param.args[0] as? SurfaceHolder ?: return
                    if (!canVirtualize()) return
                    if (camera1State(camera) == null) return
                    val surface = holder.surface
                    if (surface == null || !surface.isValid) return
                    val fake = SurfaceTexture(false)
                    param.setObjectExtra("liminspace.preview", PreviewTarget(fake, surface, null))
                    Camera1Guard.internal = true
                    try {
                        camera.setPreviewTexture(fake)
                        param.result = null
                    } catch (error: Exception) {
                        param.throwable = error
                    } finally {
                        Camera1Guard.internal = false
                    }
                }

                override fun afterHookedMethod(param: MethodHookParam) = finishPreviewTarget(param)
            },
        )

        XposedHelpers.findAndHookMethod(
            Camera::class.java, "startPreview", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val camera = param.thisObject as? Camera ?: return
                    val state = camera1State(camera) ?: return
                    if (state.fakeTexture == null) return
                    if (state.stream == null) state.stream = VcamBridge.openStream(1_000L)
                    if (state.stream == null) {
                        restoreOriginalPreview(camera, state)
                        return
                    }
                    Log.i(TAG, "Camera1: stream=${state.stream?.id}, sensor=${state.rotation}, display=${state.displayOrientation}, front=${state.front}")
                    installTrackingCallback(camera, state)
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    val camera = param.thisObject as? Camera ?: return
                    val state = camera1State(camera) ?: return
                    if (param.hasThrowable()) closePreviewStream(state) else setPreviewTarget(state)
                }
            },
        )

        XposedHelpers.findAndHookMethod(Camera::class.java, "stopPreview", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val state = camera1State(param.thisObject as Camera) ?: return
                closePreviewStream(state)
            }
        })
        XposedHelpers.findAndHookMethod(Camera::class.java, "setDisplayOrientation", Int::class.javaPrimitiveType,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.hasThrowable()) return
                    val state = camera1State(param.thisObject as Camera) ?: return
                    state.displayOrientation = param.args[0] as Int
                    setPreviewTarget(state)
                }
            },
        )
        runCatching {
            // Also covers callers that supply a Surface directly rather than a holder.
            XposedHelpers.findAndHookMethod(Camera::class.java, "setPreviewSurface", Surface::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (Camera1Guard.internal) return
                        val camera = param.thisObject as Camera
                        val surface = param.args[0] as? Surface ?: return
                        if (camera1State(camera) == null || !surface.isValid || !canVirtualize()) return
                        val fake = SurfaceTexture(false)
                        param.setObjectExtra("liminspace.preview", PreviewTarget(fake, surface, null))
                        Camera1Guard.internal = true
                        try {
                            camera.setPreviewTexture(fake)
                            param.result = null
                        } catch (error: Exception) {
                            param.throwable = error
                        } finally {
                            Camera1Guard.internal = false
                        }
                    }

                    override fun afterHookedMethod(param: MethodHookParam) = finishPreviewTarget(param)
                },
            )
        }.onFailure { Log.w(TAG, "Direct Camera1 surface hook unavailable", it) }
        XposedHelpers.findAndHookMethod(Camera::class.java, "setParameters", Camera.Parameters::class.java,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.hasThrowable()) return
                    val camera = param.thisObject as Camera
                    val state = camera1State(camera) ?: return
                    refreshPreviewFormat(camera, state)
                }
            },
        )

        hookPreviewCallback("setPreviewCallback")
        hookPreviewCallback("setPreviewCallbackWithBuffer")
        XposedHelpers.findAndHookMethod(
            Camera::class.java, "setOneShotPreviewCallback", Camera.PreviewCallback::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!canVirtualize()) return
                    val camera = param.thisObject as? Camera ?: return
                    val state = camera1State(camera) ?: return
                    val app = param.args[0] as? Camera.PreviewCallback ?: return
                    param.args[0] = Camera.PreviewCallback { data, _ ->
                        teePreview(camera, state, data)
                        app.onPreviewFrame(data, camera)
                    }
                }
            },
        )

        hookTakePicture(
            "takePicture",
            arrayOf(
                Camera.ShutterCallback::class.java,
                Camera.PictureCallback::class.java,
                Camera.PictureCallback::class.java,
            ),
            jpegArg = 2,
        )
        runCatching {
            hookTakePicture(
                "takePicture",
                arrayOf(
                    Camera.ShutterCallback::class.java,
                    Camera.PictureCallback::class.java,
                    Camera.PictureCallback::class.java,
                    Camera.PictureCallback::class.java,
                ),
                jpegArg = 3,
            )
        }.onFailure { Log.w(TAG, "4-arg takePicture hook failed", it) }

        XposedHelpers.findAndHookMethod(
            Camera::class.java, "release", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val camera = param.thisObject as? Camera ?: return
                    val state = synchronized(camera1State) { camera1State.remove(camera) } ?: return
                    clearPreviewTarget(state)
                }
            },
        )
    }

    private class PreviewTarget(val texture: SurfaceTexture, val surface: Surface, val originalTexture: SurfaceTexture?)

    private fun camera1State(camera: Camera): Camera1Session? = synchronized(camera1State) { camera1State[camera] }

    private fun finishPreviewTarget(param: XC_MethodHook.MethodHookParam) {
        if (Camera1Guard.internal || param.getObjectExtra("liminspace.keepPreview") == true) return
        val replacement = param.getObjectExtra("liminspace.preview") as? PreviewTarget
        val camera = param.thisObject as Camera
        val state = camera1State(camera)
        if (param.hasThrowable() || state == null) {
            replacement?.texture?.release()
            if (replacement?.originalTexture != null) replacement.surface.release()
            return
        }
        val wasStreaming = state.stream != null
        clearPreviewTarget(state, closeStream = replacement == null)
        if (replacement != null) {
            state.fakeTexture = replacement.texture
            state.target = replacement.surface
            state.originalTexture = replacement.originalTexture
            state.ownsTarget = replacement.originalTexture != null
            VirtualSurfaceRenderer.addDrainSurfaceTexture(replacement.texture)
            if (wasStreaming) setPreviewTarget(state)
        }
    }

    private fun setPreviewTarget(state: Camera1Session) {
        val stream = state.stream ?: return
        val target = state.target ?: return
        // Camera1 clients may request a preview orientation or rotate the original
        // sensor-space buffers in their own renderer.
        // The shared output is upright after AvatarProcessor.decodeI420().
        // Keep the EGL copy in display space; sensor/display rotation belongs
        // to the input decoder and must not be applied a second time here.
        VirtualSurfaceRenderer.setTargets(stream, listOf(target))
    }

    private fun closePreviewStream(state: Camera1Session) {
        val stream = state.stream ?: return
        state.stream = null
        VirtualSurfaceRenderer.setTargets(stream, emptyList())
        VcamBridge.close(stream)
    }

    private fun restoreOriginalPreview(camera: Camera, state: Camera1Session) {
        Camera1Guard.internal = true
        try {
            val original = state.originalTexture
            if (original != null) camera.setPreviewTexture(original)
            else XposedHelpers.callMethod(camera, "setPreviewSurface", state.target)
            clearPreviewTarget(state)
        } catch (error: Exception) {
            Log.w(TAG, "Cannot restore original Camera1 preview", error)
        } finally {
            Camera1Guard.internal = false
        }
    }

    private fun clearPreviewTarget(state: Camera1Session, closeStream: Boolean = true) {
        if (closeStream) closePreviewStream(state)
        state.fakeTexture?.let { VirtualSurfaceRenderer.removeDrainSurfaceTexture(it) }
        if (state.ownsTarget) state.target?.release()
        state.fakeTexture = null
        state.target = null
        state.originalTexture = null
        state.ownsTarget = false
    }

    private fun hookPreviewCallback(name: String) {
        XposedHelpers.findAndHookMethod(
            Camera::class.java, name, Camera.PreviewCallback::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (Camera1Guard.internal || !canVirtualize()) return
                    val camera = param.thisObject as? Camera ?: return
                    val state = camera1State(camera) ?: return
                    val app = param.args[0] as? Camera.PreviewCallback
                    state.appCallback = app
                    state.callbackInstalled = false
                    if (app == null) return
                    param.args[0] = Camera.PreviewCallback { data, _ ->
                        teePreview(camera, state, data)
                        app.onPreviewFrame(data, camera)
                    }
                }
            },
        )
    }

    private fun installTrackingCallback(camera: Camera, state: Camera1Session) {
        refreshPreviewFormat(camera, state)
        if (state.callbackInstalled) return
        // When the app registered its own preview callback, the hooked wrapper
        // already forwards frames to VcamBridge; installing a tracking callback
        // here would silently replace the app's callback.
        if (state.appCallback != null) {
            state.callbackInstalled = true
            return
        }
        val preview = state.previewFrame ?: return
        val buffer = ByteArray(preview.byteCount)
        state.callbackInstalled = true
        Camera1Guard.internal = true
        try {
            camera.setPreviewCallbackWithBuffer { data, _ ->
                teePreview(camera, state, data)
                if (data != null) runCatching { camera.addCallbackBuffer(data) }
            }
            camera.addCallbackBuffer(buffer)
        } catch (t: Throwable) {
            state.callbackInstalled = false
            Log.w(TAG, "Camera1 tracking callback failed", t)
        } finally {
            Camera1Guard.internal = false
        }
    }

    private fun teePreview(camera: Camera, state: Camera1Session, data: ByteArray?) {
        if (data == null || state.fakeTexture == null) return
        val stream = state.stream ?: return
        if (state.previewFrame == null) refreshPreviewFormat(camera, state)
        val preview = state.previewFrame ?: return
        VcamBridge.submitPreview(stream, data, preview, state.rotation, state.front)
    }

    private fun refreshPreviewFormat(camera: Camera, state: Camera1Session) {
        val parameters = runCatching { camera.parameters }.getOrNull() ?: return
        val size = parameters.previewSize ?: return
        state.previewFrame = LegacyPreviewFrame.create(size.width, size.height, parameters.previewFormat)
    }

    private fun registerCamera(camera: Camera, id: Int) {
        runCatching {
            val info = Camera.CameraInfo()
            Camera.getCameraInfo(id, info)
            val state = Camera1Session(
                rotation = info.orientation,
                front = info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT,
            )
            synchronized(camera1State) { camera1State[camera] = state }
        }.onFailure { Log.w(TAG, "registerCamera failed", it) }
    }

    private fun hookTakePicture(
        method: String,
        parameterTypes: Array<Class<*>>,
        jpegArg: Int,
    ) {
        val callback = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (!canVirtualize()) return
                val app = param.args.getOrNull(jpegArg) as? Camera.PictureCallback ?: return
                val camera = param.thisObject as? Camera ?: return
                if (app::class.java.name.contains("LiminSpace")) return
                param.args[jpegArg] = Camera.PictureCallback { data, cam ->
                    val injected = camera1State(camera)?.stream?.let { VcamBridge.encodeLatestJpeg(stream = it) } ?: data
                    app.onPictureTaken(injected, cam)
                }
                @Suppress("UNUSED_VARIABLE")
                val ignored = camera
            }
        }
        val params = parameterTypes.toMutableList<Any?>().apply { add(callback) }
        XposedHelpers.findAndHookMethod(Camera::class.java, method, *params.toTypedArray())
    }

    private fun canVirtualize(): Boolean {
        val context = AndroidAppHelper.currentApplication() ?: return false
        VcamBridge.setContext(context)
        if (!VcamBridge.isEnabled()) return false
        VcamBridge.ensureStarted()
        return true
    }

    private object Camera1Guard {
        private val flag = ThreadLocal.withInitial { false }
        var internal: Boolean
            get() = flag.get() == true
            set(value) = flag.set(value)
    }

    /** Wait for the renderer handshake. Called on the camera thread. */
}

/**
 * Tracks ImageReaders created by the app so Camera2 output rewriting can tell
 * preview/encoder surfaces from analysis/photo readers.
 */
internal object ImageReaderRegistry {

    private val readers = WeakHashMap<ImageReader, Int>()
    private val suppress = ThreadLocal.withInitial { false }

    fun install(classLoader: ClassLoader) {
        hookNewInstance(
            arrayOf(
                Int::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!,
            ),
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            hookNewInstance(
                arrayOf(
                    Int::class.javaPrimitiveType!!,
                    Int::class.javaPrimitiveType!!,
                    Int::class.javaPrimitiveType!!,
                    Int::class.javaPrimitiveType!!,
                    Long::class.javaPrimitiveType!!,
                ),
            )
        }
    }

    private fun hookNewInstance(types: Array<Class<*>>) {
        val callback = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                if (suppress.get() == true) return
                val reader = param.result as? ImageReader ?: return
                synchronized(readers) { readers[reader] = reader.imageFormat }
            }
        }
        val params = types.toMutableList<Any?>().apply { add(callback) }
        XposedHelpers.findAndHookMethod(
            ImageReader::class.java, "newInstance", *params.toTypedArray(),
        )
    }

    fun newInternalReader(
        width: Int,
        height: Int,
        format: Int,
        maxImages: Int,
    ): ImageReader {
        suppress.set(true)
        return try {
            ImageReader.newInstance(width, height, format, maxImages)
        } finally {
            suppress.set(false)
        }
    }

    fun isAppReaderSurface(surface: Surface): Boolean = synchronized(readers) {
        readers.keys.any { reader ->
            runCatching { reader.surface == surface }.getOrDefault(false)
        }
    }

    fun formatForSurface(surface: Surface): Int? = synchronized(readers) {
        readers.entries.firstOrNull { (reader, _) ->
            runCatching { reader.surface == surface }.getOrDefault(false)
        }?.value
    }

    fun isInternalReader(reader: ImageReader): Boolean = synchronized(readers) {
        readers.keys.none { it === reader }
    }
}
