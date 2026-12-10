package dev.liminspace.engine.vcam.xposed

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.EGLExt
import android.opengl.GLES20
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Tiny EGL compositor that lives in the hooked process.
 *
 * The real camera is disconnected from the app's preview/encoder surfaces and
 * wired into private sinks. Those original surfaces are then repainted with
 * RGBA frames produced by the renderer service. Any Surface works here:
 * SurfaceTexture-backed previews, SurfaceView holders and MediaCodec input
 * surfaces all accept an EGL window surface.
 */
internal object VirtualSurfaceRenderer {

    private const val TAG = "LiminSpaceVcam"
    private const val EGL_RECORDABLE_ANDROID = 0x3142

    private val lock = Any()
    private val owners = LinkedHashMap<VcamBridge.Stream, Output>()
    private val targets = LinkedHashMap<Surface, Target>()
    private val retiredTargets = ArrayList<Target>()
    private val drains = LinkedHashMap<SurfaceTexture, Drain>()
    private val retiredDrains = ArrayList<Drain>()

    @Volatile private var running = false

    private class Target(val surface: Surface) {
        var stream: VcamBridge.Stream? = null
        var sensorRotation = 0
        var rotationOverride: Int? = null
        var needsFrame = true
        var eglSurface: EGLSurface? = null
        var width = 0
        var height = 0
        var retryAtNanos = 0L
    }

    private data class Output(val surfaces: List<Surface>, val sensorRotation: Int, val rotationOverride: Int?)
    private class Texture {
        var id = 0
        var width = 0
        var height = 0
    }

    private class Drain(val texture: SurfaceTexture) {
        var attached = false
        var textureId = 0
        @Volatile var dirty = false
    }

    fun setTargets(owner: VcamBridge.Stream, surfaces: List<Surface>, sensorRotation: Int = 0, rotationOverride: Int? = null) {
        synchronized(lock) {
            if (surfaces.isEmpty()) owners.remove(owner) else owners[owner] = Output(surfaces, sensorRotation, rotationOverride)
            val wanted = owners.entries.flatMap { (stream, output) ->
                output.surfaces.filter { it.isValid }.map { it to stream }
            }.toMap()
            val iterator = targets.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (entry.key !in wanted) {
                    retiredTargets.add(entry.value)
                    iterator.remove()
                }
            }
            for ((surface, stream) in wanted) {
                val target = targets.getOrPut(surface) { Target(surface) }
                val output = owners.getValue(stream)
                if (target.stream != stream || target.rotationOverride != output.rotationOverride ||
                    target.sensorRotation != output.sensorRotation) {
                    target.stream = stream
                    target.sensorRotation = output.sensorRotation
                    target.rotationOverride = output.rotationOverride
                    target.needsFrame = true
                }
            }
        }
        if (surfaces.isNotEmpty()) start()
    }

    /** Fake Camera1 preview texture: consumed and discarded to keep the HAL fed. */
    fun addDrainSurfaceTexture(surfaceTexture: SurfaceTexture) {
        synchronized(lock) {
            if (!drains.containsKey(surfaceTexture)) {
                drains[surfaceTexture] = Drain(surfaceTexture)
                surfaceTexture.setOnFrameAvailableListener { drain ->
                    synchronized(lock) {
                        drains[drain]?.dirty = true
                    }
                }
            }
        }
        start()
    }

    fun removeDrainSurfaceTexture(surfaceTexture: SurfaceTexture) {
        surfaceTexture.setOnFrameAvailableListener(null)
        synchronized(lock) {
            drains.remove(surfaceTexture)?.let { retiredDrains.add(it) }
                ?: surfaceTexture.release()
        }
    }

    private fun start() {
        if (running) return
        synchronized(lock) {
            if (running) return
            running = true
        }
        Thread({ loop() }, "liminspace-vcam-egl").apply {
            isDaemon = true
            start()
        }
    }

    private fun loop() {
        var display = EGL14.EGL_NO_DISPLAY
        var context = EGL14.EGL_NO_CONTEXT
        var config: EGLConfig? = null
        var program = 0
        val textures = HashMap<VcamBridge.Stream, Texture>()
        var pbuffer = EGL14.EGL_NO_SURFACE
        val rgba = ByteBuffer.allocateDirect(
            dev.liminspace.engine.vcam.VcamProtocol.MAX_OUTPUT_WIDTH *
                dev.liminspace.engine.vcam.VcamProtocol.MAX_OUTPUT_HEIGHT * 4,
        ).order(ByteOrder.nativeOrder())

        try {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (display == EGL14.EGL_NO_DISPLAY) {
                Log.e(TAG, "No EGL display")
                return
            }
            val version = IntArray(2)
            if (!EGL14.eglInitialize(display, version, 0, version, 1)) {
                Log.e(TAG, "eglInitialize failed: ${EGL14.eglGetError()}")
                return
            }
            val attributes = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
                EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE,
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val configCount = IntArray(1)
            if (!EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, configCount, 0) ||
                configCount[0] == 0
            ) {
                Log.e(TAG, "No EGL config")
                return
            }
            config = configs[0]
            context = EGL14.eglCreateContext(
                display,
                config,
                EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE),
                0,
            )
            if (context == EGL14.EGL_NO_CONTEXT) {
                Log.e(TAG, "eglCreateContext failed: ${EGL14.eglGetError()}")
                return
            }
            // A tiny pbuffer keeps the GL context current while SurfaceTextures
            // are attached/drained, which is required by attachToGLContext().
            pbuffer = EGL14.eglCreatePbufferSurface(
                display,
                config,
                intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE),
                0,
            )
            if (pbuffer == EGL14.EGL_NO_SURFACE ||
                !EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
            ) {
                Log.e(TAG, "Cannot make compositor context current: ${EGL14.eglGetError()}")
                return
            }

            program = createProgram()
            if (program == 0) return

            val positionHandle = GLES20.glGetAttribLocation(program, "aPos")
            val texHandle = GLES20.glGetAttribLocation(program, "aTex")
            val sampler = GLES20.glGetUniformLocation(program, "uTex")
            val vertices = ByteBuffer.allocateDirect(4 * 4 * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer()
            vertices.put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)).position(0)
            val texCoords = ByteBuffer.allocateDirect(4 * 4 * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer()

            while (running) {
                // Return to the offscreen surface before destroying a former
                // preview/encoder surface or uploading the next frame.
                if (!EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)) {
                    Log.e(TAG, "Cannot restore offscreen compositor: ${EGL14.eglGetError()}")
                    return
                }
                val retired = synchronized(lock) {
                    retiredTargets.toList().also { retiredTargets.clear() }
                }
                retired.forEach { target -> target.eglSurface?.let { destroySurface(display, it) } }
                drainTextures()
                val activeStreams = synchronized(lock) { owners.keys.toSet() }
                val iterator = textures.iterator()
                while (iterator.hasNext()) {
                    val (stream, texture) = iterator.next()
                    if (stream !in activeStreams) {
                        GLES20.glDeleteTextures(1, intArrayOf(texture.id), 0)
                        iterator.remove()
                    }
                }
                if (activeStreams.isEmpty()) {
                    Thread.sleep(12L)
                    continue
                }
                for (stream in activeStreams) {
                    val frame = VcamBridge.readLatestFrame(stream, rgba)
                    if (frame != null) upload(textures.getOrPut(stream) { Texture() }, frame, rgba)
                    val texture = textures[stream] ?: continue
                    val snapshot = synchronized(lock) {
                        targets.values.filter { it.stream === stream && (frame != null || it.needsFrame) }
                    }
                    for (target in snapshot) {
                        val transform = synchronized(lock) {
                            if (targets[target.surface] !== target || target.stream !== stream) return@synchronized null
                            target.sensorRotation to target.rotationOverride
                        } ?: continue
                        val success = drawTarget(
                            display, context, config, target, program, texture.id,
                            positionHandle, texHandle, sampler, vertices, texCoords,
                            texture.width, texture.height, System.nanoTime(), transform.first, transform.second,
                        )
                        synchronized(lock) {
                            if (target.stream === stream && target.rotationOverride == transform.second) target.needsFrame = !success
                        }
                    }
                }
                Thread.sleep(2L)
            }
        } catch (interrupted: InterruptedException) {
            // Normal shutdown.
        } catch (t: Throwable) {
            Log.e(TAG, "EGL loop crashed", t)
        } finally {
            if (display != EGL14.EGL_NO_DISPLAY && pbuffer != EGL14.EGL_NO_SURFACE) {
                EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)
            }
            synchronized(lock) {
                for (target in targets.values + retiredTargets) {
                    target.eglSurface?.let { destroySurface(display, it) }
                    target.eglSurface = null
                }
                for (drain in drains.values + retiredDrains) {
                    if (drain.attached) {
                        runCatching { drain.texture.detachFromGLContext() }
                    }
                    drain.attached = false
                }
                retiredDrains.forEach { it.texture.release() }
                retiredDrains.clear()
                retiredTargets.clear()
            }
            if (program != 0) GLES20.glDeleteProgram(program)
            textures.values.forEach { GLES20.glDeleteTextures(1, intArrayOf(it.id), 0) }
            if (display != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(
                    display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_CONTEXT,
                )
            }
            if (display != EGL14.EGL_NO_DISPLAY) {
                if (pbuffer != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, pbuffer)
                if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
                EGL14.eglReleaseThread()
            }
            running = false
        }
    }

    private fun upload(texture: Texture, frame: VcamBridge.OutputFrame, rgba: ByteBuffer) {
        val type = GLES20.GL_TEXTURE_2D
        if (texture.id == 0) {
            val ids = IntArray(1)
            GLES20.glGenTextures(1, ids, 0)
            texture.id = ids[0]
            GLES20.glBindTexture(type, texture.id)
            GLES20.glTexParameteri(type, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(type, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(type, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(type, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        } else GLES20.glBindTexture(type, texture.id)
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
        if (texture.width != frame.width || texture.height != frame.height) {
            GLES20.glTexImage2D(type, 0, GLES20.GL_RGBA, frame.width, frame.height, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, rgba)
            texture.width = frame.width
            texture.height = frame.height
        } else {
            GLES20.glTexSubImage2D(type, 0, 0, 0, frame.width, frame.height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, rgba)
        }
    }

    private fun drainTextures() {
        val snapshot = synchronized(lock) {
            retiredDrains.forEach { drain ->
                if (drain.attached) runCatching { drain.texture.detachFromGLContext() }
                drain.texture.release()
            }
            retiredDrains.clear()
            ArrayList(drains.values)
        }
        for (drain in snapshot) {
            if (!drain.dirty) continue
            try {
                drain.dirty = false
                if (!drain.attached) {
                    val ids = IntArray(1)
                    GLES20.glGenTextures(1, ids, 0)
                    drain.textureId = ids[0]
                    try {
                        drain.texture.attachToGLContext(drain.textureId)
                        drain.attached = true
                    } catch (error: RuntimeException) {
                        GLES20.glDeleteTextures(1, ids, 0)
                        throw error
                    }
                }
                drain.texture.updateTexImage()
            } catch (t: Throwable) {
                Log.w(TAG, "SurfaceTexture drain failed", t)
                removeDrainSurfaceTexture(drain.texture)
            }
        }
    }

    private fun drawTarget(
        display: EGLDisplay,
        context: EGLContext,
        config: EGLConfig?,
        target: Target,
        program: Int,
        texture: Int,
        positionHandle: Int,
        texHandle: Int,
        sampler: Int,
        vertices: java.nio.FloatBuffer,
        texCoords: java.nio.FloatBuffer,
        frameWidth: Int,
        frameHeight: Int,
        presentationNanos: Long,
        sensorRotation: Int,
        rotationOverride: Int?,
    ): Boolean {
        if (presentationNanos < target.retryAtNanos) return false
        try {
            if (!target.surface.isValid) {
                target.eglSurface?.let {
                    destroySurface(display, it)
                    target.eglSurface = null
                }
                return false
            }
            if (target.eglSurface == null || target.eglSurface == EGL14.EGL_NO_SURFACE) {
                target.eglSurface = EGL14.eglCreateWindowSurface(
                    display, config, target.surface, intArrayOf(EGL14.EGL_NONE), 0,
                )
                if (target.eglSurface == EGL14.EGL_NO_SURFACE) {
                    Log.w(TAG, "eglCreateWindowSurface failed: ${EGL14.eglGetError()}")
                    target.eglSurface = null
                    target.retryAtNanos = presentationNanos + 250_000_000L
                    return false
                }
                val size = IntArray(2)
                EGL14.eglQuerySurface(display, target.eglSurface, EGL14.EGL_WIDTH, size, 0)
                EGL14.eglQuerySurface(display, target.eglSurface, EGL14.EGL_HEIGHT, size, 1)
                target.width = size[0].takeIf { it > 0 } ?: frameWidth
                target.height = size[1].takeIf { it > 0 } ?: frameHeight
            }
            val surface = target.eglSurface ?: return false
            if (!EGL14.eglMakeCurrent(display, surface, surface, context)) {
                Log.w(TAG, "eglMakeCurrent failed: ${EGL14.eglGetError()}")
                destroySurface(display, surface)
                target.eglSurface = null
                return false
            }
            val width = target.width.coerceAtLeast(1)
            val height = target.height.coerceAtLeast(1)
            GLES20.glViewport(0, 0, width, height)

            val frameAspect = frameWidth.toFloat() / frameHeight.toFloat()
            // A landscape camera buffer is normally in sensor coordinates; clients
            // that request an upright portrait surface consume the composed frame as-is.
            val rotation = rotationOverride ?: PreviewOrientation.forBuffer(sensorRotation, width, height)
            val quarterTurn = rotation == 90 || rotation == 270
            val targetAspect = if (quarterTurn) height.toFloat() / width else width.toFloat() / height
            var u0 = 0f
            var u1 = 1f
            var v0 = 0f
            var v1 = 1f
            if (targetAspect > frameAspect) {
                val visible = frameAspect / targetAspect
                v0 = (1f - visible) / 2f
                v1 = 1f - v0
            } else {
                val visible = targetAspect / frameAspect
                u0 = (1f - visible) / 2f
                u1 = 1f - u0
            }
            // Bitmap/shared memory is top-down; GL textures are bottom-up.
            texCoords.clear()
            when (rotation) {
                90 -> texCoords.put(u0).put(v0).put(u0).put(v1).put(u1).put(v0).put(u1).put(v1)
                180 -> texCoords.put(u1).put(v0).put(u0).put(v0).put(u1).put(v1).put(u0).put(v1)
                270 -> texCoords.put(u1).put(v1).put(u1).put(v0).put(u0).put(v1).put(u0).put(v0)
                else -> texCoords.put(u0).put(v1).put(u1).put(v1).put(u0).put(v0).put(u1).put(v0)
            }.position(0)

            GLES20.glUseProgram(program)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture)
            GLES20.glUniform1i(sampler, 0)

            GLES20.glEnableVertexAttribArray(positionHandle)
            GLES20.glVertexAttribPointer(positionHandle, 2, GLES20.GL_FLOAT, false, 0, vertices)
            GLES20.glEnableVertexAttribArray(texHandle)
            GLES20.glVertexAttribPointer(texHandle, 2, GLES20.GL_FLOAT, false, 0, texCoords)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GLES20.glDisableVertexAttribArray(positionHandle)
            GLES20.glDisableVertexAttribArray(texHandle)

            EGLExt.eglPresentationTimeANDROID(display, surface, presentationNanos)
            if (!EGL14.eglSwapBuffers(display, surface)) {
                val error = EGL14.eglGetError()
                Log.w(TAG, "eglSwapBuffers failed: $error")
                if (error == EGL14.EGL_BAD_SURFACE || error == EGL14.EGL_BAD_NATIVE_WINDOW) {
                    destroySurface(display, surface)
                    target.eglSurface = null
                }
                return false
            }
            return true
        } catch (t: Throwable) {
            Log.w(TAG, "drawTarget failed", t)
            target.eglSurface?.let { destroySurface(display, it) }
            target.eglSurface = null
            return false
        }
    }

    private fun destroySurface(display: EGLDisplay, surface: EGLSurface) {
        runCatching {
            EGL14.eglDestroySurface(display, surface)
        }
    }

    private fun createProgram(): Int {
        val vertex = compileShader(
            GLES20.GL_VERTEX_SHADER,
            """
            attribute vec2 aPos;
            attribute vec2 aTex;
            varying vec2 vTex;
            void main() {
                gl_Position = vec4(aPos, 0.0, 1.0);
                vTex = aTex;
            }
            """.trimIndent(),
        )
        val fragment = compileShader(
            GLES20.GL_FRAGMENT_SHADER,
            """
            precision mediump float;
            uniform sampler2D uTex;
            varying vec2 vTex;
            void main() {
                gl_FragColor = texture2D(uTex, vTex);
            }
            """.trimIndent(),
        )
        if (vertex == 0 || fragment == 0) return 0
        val program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vertex)
        GLES20.glAttachShader(program, fragment)
        GLES20.glLinkProgram(program)
        val status = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0)
        if (status[0] != GLES20.GL_TRUE) {
            Log.e(TAG, "Program link failed: ${GLES20.glGetProgramInfoLog(program)}")
            GLES20.glDeleteProgram(program)
            return 0
        }
        GLES20.glDeleteShader(vertex)
        GLES20.glDeleteShader(fragment)
        return program
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] != GLES20.GL_TRUE) {
            Log.e(TAG, "Shader compile failed: ${GLES20.glGetShaderInfoLog(shader)}")
            GLES20.glDeleteShader(shader)
            return 0
        }
        return shader
    }
}
