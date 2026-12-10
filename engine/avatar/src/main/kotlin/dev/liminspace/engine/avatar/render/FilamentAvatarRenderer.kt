package dev.liminspace.engine.avatar.render

import android.graphics.Bitmap
import com.google.android.filament.Camera
import com.google.android.filament.Engine
import com.google.android.filament.EntityManager
import com.google.android.filament.Filament
import com.google.android.filament.IndirectLight
import com.google.android.filament.LightManager
import com.google.android.filament.RenderTarget
import com.google.android.filament.Renderer
import com.google.android.filament.Scene
import com.google.android.filament.Texture
import com.google.android.filament.View
import com.google.android.filament.Viewport
import com.google.android.filament.gltfio.AssetLoader
import com.google.android.filament.gltfio.FilamentAsset
import com.google.android.filament.gltfio.Gltfio
import com.google.android.filament.gltfio.ResourceLoader
import com.google.android.filament.gltfio.UbershaderProvider
import dev.liminspace.engine.avatar.face.FaceExpression
import dev.liminspace.engine.avatar.face.HeadPose
import dev.liminspace.engine.avatar.body.BodyTrackingObservation
import org.json.JSONObject
import timber.log.Timber
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlin.math.max

/**
 * Headless Filament renderer for VRM / GLB avatars.
 *
 * The model is rendered into an offscreen RGBA RenderTarget, read back into a
 * reusable Bitmap and composited by [AvatarProcessor]. Rendering happens on
 * the session's single render thread because Filament is thread-affine.
 *
 * Model conventions:
 *  - VRM 0.x faces -Z in glTF space, so it is rotated 180° to face the camera;
 *  - VRM 1.0 and regular glTF face +Z and need no flip;
 *  - the model is normalised to 1.65 m and grounded at y = 0.
 */
class FilamentAvatarRenderer(
    private val width: Int,
    private val height: Int,
) : AutoCloseable {

    init {
        // Filament's Java classes do not load their JNI libraries on their own;
        // touching Engine.create() without these calls throws UnsatisfiedLinkError.
        Filament.init()
        Gltfio.init()
    }

    private val engine: Engine = Engine.create(Engine.Backend.OPENGL)
    private val scene: Scene = engine.createScene()
    private val view: View = engine.createView()
    private val camera: Camera = engine.createCamera(engine.entityManager.create())
    private val renderer: Renderer = engine.createRenderer()
    private val entityManager: EntityManager = engine.entityManager
    private val transforms = engine.transformManager
    private val renderables = engine.renderableManager
    private val lights = engine.lightManager

    private val materialProvider = UbershaderProvider(engine)
    private val assetLoader = AssetLoader(engine, materialProvider, entityManager)
    private val resourceLoader = ResourceLoader(engine)

    private var colorTexture: Texture? = null
    private var depthTexture: Texture? = null
    private var renderTarget: RenderTarget? = null
    private var indirectLight: IndirectLight? = null
    private val lightEntities = ArrayList<Int>()
    private var asset: FilamentAsset? = null
    private var rig: VrmRig? = null
    private var loadedPath: String? = null
    private var loadedModified: Long = 0L
    private var modelScale = 1f
    private var modelCenterY = 0f
    private var vrm0 = false

    private val pixels by lazy { ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.nativeOrder()) }
    // Filament's readback is top-down RGBA, matching Android's native bitmap layout.
    private val bitmap: Bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    private var pendingReadback = CountDownLatch(0)
    private class Readback(size: Int) {
        val pixels: ByteBuffer = ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder())
        var completed = CountDownLatch(0)
        var submittedAt = 0L
        var closeUp = false
        var viewGeneration = 0
    }
    private val readbacks by lazy { Array(2) { Readback(width * height * 4) } }
    private val readyExecutor = Executor { it.run() }
    private var deferredReadbackEnabled = true

    var lastError: String? = null
        private set

    var isModelLoaded: Boolean = false
        private set

    init {
        setupRendering()
    }

    private fun setupRendering() {
        colorTexture = Texture.Builder()
            .width(width)
            .height(height)
            .levels(1)
            .sampler(Texture.Sampler.SAMPLER_2D)
            .format(Texture.InternalFormat.RGBA8)
            .usage(
                Texture.Usage.COLOR_ATTACHMENT or
                    Texture.Usage.SAMPLEABLE or
                    Texture.Usage.BLIT_SRC,
            )
            .build(engine)
        depthTexture = Texture.Builder()
            .width(width)
            .height(height)
            .levels(1)
            .sampler(Texture.Sampler.SAMPLER_2D)
            .format(Texture.InternalFormat.DEPTH24)
            .usage(Texture.Usage.DEPTH_ATTACHMENT)
            .build(engine)
        renderTarget = RenderTarget.Builder()
            .texture(RenderTarget.AttachmentPoint.COLOR, colorTexture!!)
            .texture(RenderTarget.AttachmentPoint.DEPTH, depthTexture!!)
            .build(engine)

        view.setScene(scene)
        view.setCamera(camera)
        view.setViewport(Viewport(0, 0, width, height))
        view.setRenderTarget(renderTarget)
        view.setBlendMode(View.BlendMode.TRANSLUCENT)
        view.setPostProcessingEnabled(false)
        view.setAntiAliasing(View.AntiAliasing.NONE)
        view.setShadowingEnabled(false)

        renderer.clearOptions = Renderer.ClearOptions().apply {
            clearColor = floatArrayOf(0f, 0f, 0f, 0f)
            clear = true
            discard = true
        }

        val key = entityManager.create()
        LightManager.Builder(LightManager.Type.DIRECTIONAL)
            .direction(-0.35f, -1f, -0.55f)
            .color(1f, 0.97f, 0.93f)
            .intensity(80_000f)
            .castShadows(false)
            .build(engine, key)
        scene.addEntity(key)
        lightEntities.add(key)

        val fill = entityManager.create()
        LightManager.Builder(LightManager.Type.DIRECTIONAL)
            .direction(0.65f, -0.25f, 0.8f)
            .color(0.72f, 0.78f, 1f)
            .intensity(22_000f)
            .castShadows(false)
            .build(engine, fill)
        scene.addEntity(fill)
        lightEntities.add(fill)

        indirectLight = IndirectLight.Builder()
            .irradiance(
                1,
                floatArrayOf(18_000f, 17_000f, 26_000f),
            )
            .intensity(1.0f)
            .build(engine)
        scene.indirectLight = indirectLight
    }

    /**
     * Loads (or swaps) a model. Returns false and keeps the previous model
     * when the file cannot be parsed.
     */
    fun loadModel(path: String): Boolean {
        val file = File(path)
        if (!file.isFile) {
            lastError = "Model not found: $path"
            return false
        }
        val modified = file.lastModified()
        if (path == loadedPath && modified == loadedModified && isModelLoaded) return true
        val bytes = runCatching { file.readBytes() }.getOrElse {
            lastError = "Cannot read model: ${it.message}"
            return false
        }
        val buffer = ByteBuffer.allocateDirect(bytes.size)
            .order(ByteOrder.nativeOrder())
            .apply {
                put(bytes)
                flip()
            }
        val info = GlbInfo.parse(buffer)
        if (!info.looksLikeGltf) {
            lastError = "Not a GLB/VRM file"
            return false
        }

        val loaded = runCatching { assetLoader.createAsset(info.filamentBuffer ?: buffer) }.getOrElse {
            lastError = "glTF load failed: ${it.message}"
            Timber.w(it, "createAsset failed")
            return false
        }
        if (loaded == null) {
            lastError = "glTF loader returned no asset"
            return false
        }
        if (loaded.renderableEntities.isEmpty() || loaded.resourceUris.any { !it.startsWith("data:") }) {
            assetLoader.destroyAsset(loaded)
            lastError = "Model has no renderable meshes or references external resources"
            return false
        }
        runCatching { resourceLoader.loadResources(loaded) }
            .onFailure {
                assetLoader.destroyAsset(loaded)
                lastError = "Model resources failed: ${it.message}"
                Timber.w(it, "loadResources failed")
                return false
            }
        destroyModel()
        asset = loaded
        vrm0 = info.vrm0
        scene.addEntities(loaded.renderableEntities)
        val box = loaded.boundingBox
        val halfHeight = max(0.01f, box.halfExtent[1])
        modelScale = 1.65f / (halfHeight * 2f)
        modelCenterY = box.center[1]
        applyRootTransform(0f, null)
        rig = runCatching { VrmRig(loaded, transforms, renderables, info.legacyMorphNames) }
            .onFailure { Timber.w(it, "VrmRig setup failed") }
            .getOrNull()
        loaded.releaseSourceData()
        loadedPath = path
        loadedModified = modified
        isModelLoaded = true
        lastError = null
        Timber.i("Avatar model loaded: %s (vrm0=%s, bones=%s)", file.name, vrm0, rig != null)
        return true
    }

    private fun applyRootTransform(offsetX: Float, pose: HeadPose?, offsetY: Float = 0f) {
        val root = asset?.root ?: return
        val instance = transforms.getInstance(root)
        if (instance == 0) return
        val scale = Mat4.scale(modelScale, modelScale, modelScale)
        val yaw = if (vrm0) Math.toRadians(180.0).toFloat() else 0f
        val facing = Mat4.rotationY(yaw)
        val rotation = if (pose == null) facing else Mat4.multiply(
            Mat4.headRotation(
                Math.toRadians(pose.yawDeg.toDouble()).toFloat(),
                Math.toRadians(-pose.pitchDeg.toDouble()).toFloat(),
                Math.toRadians(-pose.rollDeg.toDouble()).toFloat(),
            ),
            facing,
        )
        val translation = Mat4.translation(
            offsetX,
            0.825f - modelCenterY * modelScale + offsetY,
            0f,
        )
        val transform = Mat4.multiply(translation, Mat4.multiply(rotation, scale))
        transforms.setTransform(instance, transform)
    }

    /**
     * Renders one frame. Returns the internal Bitmap (valid until the next
     * call) or null when no model is loaded / readback timed out.
     */
    fun render(
        pose: HeadPose,
        expression: FaceExpression,
        timeSeconds: Float,
        offsetX: Float = 0f,
        closeUp: Boolean = false,
        avatarZoom: Float = 1f,
        offsetY: Float = 0f,
        lightIntensity: Float = 1f,
        cameraDistance: Float = 1f,
        bodyTracking: BodyTrackingObservation? = null,
        asynchronous: Boolean = false,
        viewGeneration: Int = 0,
    ): Bitmap? {
        val current = asset ?: return null
        if (!isModelLoaded || pendingReadback.count != 0L) return null
        val target = renderTarget ?: return null

        val now = System.nanoTime()
        var result: Bitmap? = null
        val slot = if (asynchronous && deferredReadbackEnabled) {
            // skipFrame pumps PBO fences and callback delivery in Filament's
            // OpenGL backend without waiting for the GPU to finish the scene.
            if (readbacks.any { it.submittedAt != 0L }) renderer.skipFrame(now)
            val oldestPending = readbacks.firstOrNull { it.completed.count != 0L && now - it.submittedAt > 250_000_000L }
            if (oldestPending != null) {
                Timber.w("Deferred Filament readback stalled; switching to synchronous readback")
                engine.flushAndWait()
                deferredReadbackEnabled = false
            }
            val completed = readbacks.filter { it.submittedAt != 0L && it.completed.count == 0L }
            completed.filter { it.closeUp == closeUp && it.viewGeneration == viewGeneration }
                .maxByOrNull { it.submittedAt }?.let {
                    it.pixels.rewind()
                    bitmap.copyPixelsFromBuffer(it.pixels)
                    result = bitmap
                }
            completed.forEach { it.submittedAt = 0L }
            if (deferredReadbackEnabled) readbacks.firstOrNull { it.submittedAt == 0L } ?: return result else null
        } else null

        val currentRig = rig
        // Telegram crops the portrait camera frame to a centered square for
        // video circles. Keep the head and shoulders inside that crop in the
        // full-avatar view instead of centering the entire standing model.
        val centerY = if (closeUp) (currentRig?.headHeight() ?: 1.46f) + 0.085f else 1.43f
        val distance = if (closeUp) {
            0.64
        } else {
            1.38 * cameraDistance.coerceIn(0.3f, 3f) / avatarZoom.coerceIn(0.75f, 1.65f)
        }
        val lightScale = lightIntensity.coerceIn(0.1f, 8f)
        if (lightEntities.size >= 2) {
            lights.setIntensity(lights.getInstance(lightEntities[0]), 80_000f * lightScale)
            lights.setIntensity(lights.getInstance(lightEntities[1]), 22_000f * lightScale)
        }
        indirectLight?.setIntensity(lightScale)
        camera.setProjection(40.0, width.toDouble() / height, 0.05, 20.0, Camera.Fov.VERTICAL)
        camera.lookAt(0.0, centerY.toDouble(), distance, 0.0, centerY.toDouble(), 0.0, 0.0, 1.0, 0.0)
        val animator = current.instance?.animator
        transforms.openLocalTransformTransaction()
        try {
            val hasHead = currentRig?.headBoneFound == true
            applyRootTransform(offsetX, pose.takeUnless { hasHead }, offsetY)
            if (!hasHead && animator != null && animator.animationCount > 0) {
                animator.applyAnimation(0, timeSeconds % max(0.1f, animator.getAnimationDuration(0)))
            }
        } finally {
            transforms.commitLocalTransformTransaction()
        }
        // Retargeting reads each parent's updated world transform.
        currentRig?.apply(pose, expression, bodyTracking)
        animator?.updateBoneMatrices()

        renderer.renderStandaloneView(view)
        if (slot != null) {
            val waiter = CountDownLatch(1)
            slot.completed = waiter
            slot.submittedAt = now
            slot.closeUp = closeUp
            slot.viewGeneration = viewGeneration
            readPixels(target, slot.pixels, waiter)
            engine.flush()
            return result
        }
        val waiter = CountDownLatch(1)
        pendingReadback = waiter
        readPixels(target, pixels, waiter)
        engine.flushAndWait()
        if (!waiter.await(700L, TimeUnit.MILLISECONDS)) {
            Timber.w("Filament readback timed out")
            return null
        }
        pixels.rewind()
        bitmap.copyPixelsFromBuffer(pixels)
        return bitmap
    }

    private fun readPixels(target: RenderTarget, buffer: ByteBuffer, waiter: CountDownLatch) {
        buffer.clear()
        val descriptor = Texture.PixelBufferDescriptor(
            buffer,
            Texture.Format.RGBA,
            Texture.Type.UBYTE,
            1,
            0,
            0,
            0,
            readyExecutor,
            Runnable { waiter.countDown() },
        )
        renderer.readPixels(target, 0, 0, width, height, descriptor)
    }

    private fun destroyModel() {
        val current = asset ?: return
        scene.removeEntities(current.renderableEntities)
        runCatching { assetLoader.destroyAsset(current) }
        asset = null
        rig = null
        isModelLoaded = false
        loadedPath = null
        loadedModified = 0L
    }

    override fun close() {
        runCatching { engine.flushAndWait() }
        destroyModel()
        resourceLoader.destroy()
        assetLoader.destroy()
        materialProvider.destroy()
        lightEntities.forEach { entity ->
            runCatching { scene.removeEntity(entity) }
            runCatching { engine.destroyEntity(entity) }
        }
        lightEntities.clear()
        renderTarget?.let { runCatching { engine.destroyRenderTarget(it) } }
        colorTexture?.let { runCatching { engine.destroyTexture(it) } }
        depthTexture?.let { runCatching { engine.destroyTexture(it) } }
        indirectLight?.let { runCatching { engine.destroyIndirectLight(it) } }
        renderTarget = null
        colorTexture = null
        depthTexture = null
        indirectLight = null
        runCatching { engine.destroyRenderer(renderer) }
        runCatching { engine.destroyView(view) }
        runCatching { engine.destroyCameraComponent(camera.entity) }
        runCatching { engine.destroyEntity(camera.entity) }
        runCatching { engine.destroyScene(scene) }
        runCatching { engine.destroy() }
        bitmap.recycle()
    }

}

/** Reads just enough of a GLB to tell VRM 0.x from VRM 1.0 / plain glTF. */
internal data class GlbInfo(
    val looksLikeGltf: Boolean,
    val vrm0: Boolean,
    val legacyMorphNames: Map<String, List<String>> = emptyMap(),
    val filamentBuffer: ByteBuffer? = null,
) {
    companion object {
        fun parse(buffer: ByteBuffer): GlbInfo {
            val source = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
            if (source.remaining() < 12) return GlbInfo(false, false)
            val invalid = GlbInfo(false, false)
            val binary = source.getInt(source.position()) == GLB_MAGIC
            val jsonLength = if (binary) {
                source.int // magic
                if (source.int != 2 || source.int != buffer.remaining() || source.remaining() < 8) {
                    return invalid
                }
                val chunkLength = source.int
                val chunkType = source.int
                if (chunkType != JSON_CHUNK || chunkLength !in 1..source.remaining()) return invalid
                chunkLength
            } else {
                source.remaining()
            }
            val bytes = ByteArray(jsonLength)
            source.get(bytes)
            val text = bytes.toString(Charsets.UTF_8)
            val json = runCatching { JSONObject(text.removePrefix("\uFEFF")) }
                .getOrNull() ?: return invalid
            if (json.optJSONObject("asset")?.optString("version") != "2.0") return invalid
            val vrm0 = json.optJSONObject("extensions")?.optJSONObject("VRM") != null
            val normalized = escapedImageMime.replace(text) { match -> match.groupValues[1] + "/" }
            val filamentBuffer = if (normalized != text) {
                packForFilament(normalized.toByteArray(Charsets.UTF_8), binary, source)
            } else {
                null
            }
            return GlbInfo(true, vrm0, if (vrm0) legacyMorphNames(json) else emptyMap(), filamentBuffer)
        }

        // gltfio 1.56 looks up the raw MIME token; older VRoid files use image\/png.
        private val escapedImageMime = Regex("""("mimeType"\s*:\s*"image)\\/""")
        private const val GLB_MAGIC = 0x46546C67
        private const val JSON_CHUNK = 0x4E4F534A
        private const val GLB_JSON_OFFSET = 20

        private fun packForFilament(json: ByteArray, binary: Boolean, trailingChunks: ByteBuffer): ByteBuffer {
            if (!binary) return ByteBuffer.allocateDirect(json.size).apply {
                put(json)
                flip()
            }
            val padding = (4 - json.size % 4) % 4
            val size = GLB_JSON_OFFSET + json.size + padding + trailingChunks.remaining()
            return ByteBuffer.allocateDirect(size).order(ByteOrder.LITTLE_ENDIAN).apply {
                putInt(GLB_MAGIC)
                putInt(2)
                putInt(size)
                putInt(json.size + padding)
                putInt(JSON_CHUNK)
                put(json)
                repeat(padding) { put(0x20.toByte()) }
                put(trailingChunks)
                flip()
            }
        }

        // Older VRoid exports put names on primitives rather than on the mesh.
        // gltfio only exposes mesh-level names, so keep the older names by node.
        private fun legacyMorphNames(json: JSONObject): Map<String, List<String>> {
            val nodes = json.optJSONArray("nodes") ?: return emptyMap()
            val meshes = json.optJSONArray("meshes") ?: return emptyMap()
            return buildMap {
                for (index in 0 until nodes.length()) {
                    val node = nodes.optJSONObject(index) ?: continue
                    val name = node.optString("name").takeIf { it.isNotBlank() } ?: continue
                    val mesh = meshes.optJSONObject(node.optInt("mesh", -1)) ?: continue
                    val names = mesh.optJSONArray("primitives")?.optJSONObject(0)
                        ?.optJSONObject("extras")?.optJSONArray("targetNames") ?: continue
                    put(name, List(names.length()) { names.optString(it) })
                }
            }
        }
    }
}
