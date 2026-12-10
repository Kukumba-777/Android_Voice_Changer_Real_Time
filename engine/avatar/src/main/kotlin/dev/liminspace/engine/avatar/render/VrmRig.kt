package dev.liminspace.engine.avatar.render

import com.google.android.filament.RenderableManager
import com.google.android.filament.TransformManager
import com.google.android.filament.gltfio.FilamentAsset
import dev.liminspace.engine.avatar.face.FaceExpression
import dev.liminspace.engine.avatar.face.HeadPose
import dev.liminspace.engine.avatar.body.BodyLandmarks
import dev.liminspace.engine.avatar.body.BodySide
import dev.liminspace.engine.avatar.body.BodyTrackingObservation
import dev.liminspace.engine.avatar.body.HandLandmarks
import dev.liminspace.engine.avatar.body.HandObservation
import timber.log.Timber
import kotlin.math.sin

/**
 * Maps the glTF skeleton of a humanoid model onto the tracked head.
 *
 * Works with VRM 0.x (`J_Bip_C_Head`), VRM 1.0 (`head`, `leftUpperArm`) and
 * generic Mixamo-style names. Missing bones are simply skipped, so a plain
 * GLB still renders and follows the camera with its root transform.
 */
internal class VrmRig(
    private val asset: FilamentAsset,
    private val transforms: TransformManager,
    private val renderables: RenderableManager,
    private val legacyMorphNames: Map<String, List<String>>,
) {
    private data class Bone(val entity: Int, val instance: Int, val base: FloatArray)

    private class MorphSet(
        val entity: Int,
        val count: Int,
        val blinkLeft: Int,
        val blinkRight: Int,
        val jaw: Int,
        val smile: Int,
    ) {
        val weights = FloatArray(count)
    }

    private val bones = HashMap<String, Bone>()
    private val morphs = ArrayList<MorphSet>()
    private val rotation = FloatArray(16)
    private val parentWorld = FloatArray(16)

    var headBoneFound = false
        private set

    init {
        indexBones()
        indexMorphs()
    }

    private fun indexBones() {
        val candidates = asset.entities
        for (entity in candidates) {
            val instance = transforms.getInstance(entity)
            if (instance == 0) continue
            val name = asset.getName(entity) ?: continue
            val key = classify(name) ?: continue
            if (bones.containsKey(key)) continue
            val base = transforms.getTransform(instance, FloatArray(16))
            bones[key] = Bone(entity, instance, base)
        }
        headBoneFound = bones.containsKey("head")
        Timber.d("VrmRig: %d bones mapped, head=%s", bones.size, headBoneFound)
    }

    private fun classify(rawName: String): String? {
        val n = rawName.lowercase()
            .replace("_", "")
            .replace("-", "")
            .replace(" ", "")
        if (n.isEmpty()) return null

        val left = n.contains("left") || n.contains("bipl") ||
            n.contains("lupperarm") || n.contains("llowerarm") || n.contains("lhand") ||
            n.contains("lshoulder")
        val right = n.contains("right") || n.contains("bipr") ||
            n.contains("rupperarm") || n.contains("rlowerarm") || n.contains("rhand") ||
            n.contains("rshoulder")
        val sidePrefix = when {
            left -> "left"
            right -> "right"
            else -> null
        }
        val finger = when {
            n.contains("thumb") -> "Thumb"
            n.contains("index") || n.contains("pointer") -> "Index"
            n.contains("middle") -> "Middle"
            n.contains("ring") -> "Ring"
            n.contains("pinky") || n.contains("little") -> "Pinky"
            else -> null
        }
        if (sidePrefix != null && finger != null) {
            val segment = when {
                n.endsWith("1") || n.contains("proximal") -> "Proximal"
                n.endsWith("2") || n.contains("intermediate") -> "Intermediate"
                else -> "Distal"
            }
            return "$sidePrefix$finger$segment"
        }

        return when {
            n.contains("upperchest") -> "upperChest"
            n.contains("chest") -> "chest"
            n.contains("spine") -> "spine"
            n.contains("hips") || n == "hip" -> "hips"
            n.contains("neck") -> "neck"
            n.endsWith("head") -> "head"
            n.contains("shoulder") -> if (left) "leftShoulder" else if (right) "rightShoulder" else null
            n.contains("upperarm") || n.endsWith("leftarm") || n.endsWith("rightarm") ->
                if (left) "leftUpperArm" else if (right) "rightUpperArm" else null
            n.contains("lowerarm") || n.contains("forearm") ->
                if (left) "leftLowerArm" else if (right) "rightLowerArm" else null
            n.contains("hand") && !n.contains("thumb") ->
                if (left) "leftHand" else if (right) "rightHand" else null
            n.contains("upperleg") || n.contains("upleg") || n.contains("thigh") ->
                if (left) "leftUpperLeg" else if (right) "rightUpperLeg" else null
            n.contains("lowerleg") || n.contains("calf") || n.contains("shin") ||
                n.endsWith("leftleg") || n.endsWith("rightleg") ->
                if (left) "leftLowerLeg" else if (right) "rightLowerLeg" else null
            n.contains("foot") && !n.contains("toe") ->
                if (left) "leftFoot" else if (right) "rightFoot" else null
            n.contains("toe") -> if (left) "leftToes" else if (right) "rightToes" else null
            else -> null
        }
    }

    private fun indexMorphs() {
        for (entity in asset.renderableEntities) {
            val nativeNames = runCatching { asset.getMorphTargetNames(entity) }.getOrNull().orEmpty()
            val names = if (nativeNames.any { !it.isNullOrBlank() }) {
                nativeNames.toList()
            } else {
                legacyMorphNames[asset.getName(entity)] ?: continue
            }
            val instance = renderables.getInstance(entity)
            if (instance == 0) continue
            val count = renderables.getMorphTargetCount(instance)
            var blinkLeft = -1
            var blinkRight = -1
            var blinkAny = -1
            var jaw = -1
            var smile = -1
            names.take(count).forEachIndexed { index, raw ->
                val name = (raw ?: "").lowercase().replace("_", "").replace("-", "")
                val isLeft = name.contains("left") || name.endsWith("l")
                val isRight = name.contains("right") || name.endsWith("r")
                when {
                    name.contains("eyeclose") || name.contains("blink") -> {
                        if (isLeft) blinkLeft = index
                        else if (isRight) blinkRight = index
                        else blinkAny = index
                    }
                    name.contains("moutha") || name.contains("jawopen") ||
                        name.contains("mouthopen") || name.contains("visemeaa") ||
                        name == "a" || name.endsWith("fclmtha") -> jaw = index
                    name.contains("mouthjoy") || name.contains("mouthsmile") ||
                        name.contains("smile") || name.endsWith("fclmthjoy") -> smile = index
                }
            }
            if (blinkLeft < 0) blinkLeft = blinkAny
            if (blinkRight < 0) blinkRight = blinkAny
            if (blinkLeft < 0 && blinkRight < 0 && jaw < 0 && smile < 0) continue
            morphs.add(
                MorphSet(
                    entity = entity,
                    count = count,
                    blinkLeft = blinkLeft,
                    blinkRight = blinkRight,
                    jaw = jaw,
                    smile = smile,
                ),
            )
        }
        Timber.d("VrmRig: %d morph sets", morphs.size)
    }

    fun apply(pose: HeadPose, expression: FaceExpression, tracking: BodyTrackingObservation? = null) {
        val yaw = Math.toRadians(pose.yawDeg.toDouble()).toFloat()
        val pitch = Math.toRadians(-pose.pitchDeg.toDouble()).toFloat()
        val roll = Math.toRadians(-pose.rollDeg.toDouble()).toFloat()

        rotateInScene("spine", yaw * 0.05f, 0f, 0f)
        rotateInScene("chest", yaw * 0.08f, pitch * 0.10f, 0f)
        rotateInScene("neck", yaw * 0.22f, pitch * 0.25f, roll * 0.22f)
        rotateInScene("head", yaw * 0.72f, pitch * 0.55f, roll * 0.65f)

        applyArmPose(yaw, roll)
        applyTrackedBody(tracking)
        applyMorphs(expression)
    }

    private fun applyTrackedBody(tracking: BodyTrackingObservation?) {
        val body = tracking?.body
        for (limb in limbs) {
            if (limb.isLeg) restoreBone(limb.bone)
            if (body == null || !body.isVisible(limb.start) || !body.isVisible(limb.end)) continue
            val aspect = body.imageWidth.toFloat() / body.imageHeight
            aimBone(limb.bone, limb.child, Direction(
                (body.x(limb.end) - body.x(limb.start)) * aspect,
                body.y(limb.start) - body.y(limb.end),
                (body.z(limb.start) - body.z(limb.end)) * aspect,
            ), limb.maxAngle)
        }
        for (side in listOf("left", "right")) {
            restoreBone("${side}Hand")
            for (finger in fingers) {
                restoreBone("$side${finger.name}Proximal")
                restoreBone("$side${finger.name}Intermediate")
            }
        }
        val assigned = mutableSetOf<BodySide>()
        for (hand in tracking?.hands.orEmpty()) {
            val wrist = HandLandmarks.WRIST
            val palm = HandLandmarks.MIDDLE_MCP
            val aspect = hand.imageWidth.toFloat() / hand.imageHeight
            val handedness = if (body != null && body.isVisible(BodyLandmarks.LEFT_WRIST) &&
                body.isVisible(BodyLandmarks.RIGHT_WRIST)
            ) {
                fun distance(index: Int): Float {
                    val x = (hand.x(wrist) - body.x(index)) * aspect
                    val y = hand.y(wrist) - body.y(index)
                    return x * x + y * y
                }
                if (distance(BodyLandmarks.LEFT_WRIST) < distance(BodyLandmarks.RIGHT_WRIST)) BodySide.LEFT
                else BodySide.RIGHT
            } else hand.side
            if (!assigned.add(handedness)) continue
            val side = if (handedness == BodySide.LEFT) "left" else "right"
            aimBone("${side}Hand", "${side}MiddleProximal", hand.direction(wrist, palm, aspect), 0.85f)
            for (finger in fingers) {
                val key = "$side${finger.name}"
                aimBone("${key}Proximal", "${key}Intermediate",
                    hand.direction(finger.start, finger.start + 1, aspect), 1.05f)
                aimBone("${key}Intermediate", "${key}Distal",
                    hand.direction(finger.start + 1, finger.start + 2, aspect), 1.05f)
            }
        }
    }

    private fun HandObservation.direction(start: Int, end: Int, aspect: Float) = Direction(
        (x(end) - x(start)) * aspect,
        y(start) - y(end),
        (z(start) - z(end)) * aspect,
    )

    private fun restoreBone(key: String) {
        val bone = bones[key] ?: return
        transforms.setTransform(bone.instance, bone.base)
    }

    private fun aimBone(key: String, childKey: String, sceneDirection: Direction, maxAngle: Float) {
        val bone = bones[key] ?: return
        val child = bones[childKey] ?: return
        if (transforms.getParent(child.instance) != bone.entity) return
        val axis = Direction(child.base[12], child.base[13], child.base[14])
        val rest = Mat4.transformDirection(bone.base, axis)
        val target = Mat4.inverseDirection(parentTransform(bone), sceneDirection) ?: return
        val delta = Mat4.swing(rest, target, maxAngle) ?: return
        rotateInParent(bone, delta)
    }

    private fun rotateInScene(key: String, yaw: Float, pitch: Float, roll: Float) {
        val bone = bones[key] ?: return
        val parent = parentTransform(bone)
        val x = Mat4.inverseDirection(parent, Direction(1f, 0f, 0f))?.normalized() ?: return
        val y = Mat4.inverseDirection(parent, Direction(0f, 1f, 0f))?.normalized() ?: return
        val z = Mat4.inverseDirection(parent, Direction(0f, 0f, 1f))?.normalized() ?: return
        val yawPitch = Mat4.multiply(Mat4.axisRotation(y, yaw), Mat4.axisRotation(x, pitch))
        rotateInParent(bone, Mat4.multiply(yawPitch, Mat4.axisRotation(z, roll)))
    }

    private fun parentTransform(bone: Bone): FloatArray {
        val parent = transforms.getInstance(transforms.getParent(bone.instance))
        return if (parent != 0) transforms.getWorldTransform(parent, parentWorld) else Mat4.identity()
    }

    private fun rotateInParent(bone: Bone, delta: FloatArray) {
        Mat4.multiply(delta, bone.base, rotation)
        for (index in 12..14) rotation[index] = bone.base[index]
        transforms.setTransform(bone.instance, rotation)
    }

    private data class Limb(val bone: String, val child: String, val start: Int, val end: Int, val maxAngle: Float) {
        val isLeg: Boolean get() = bone.endsWith("Leg")
    }

    private data class Finger(val name: String, val start: Int)

    private companion object {
        val fingers = listOf(
            Finger("Thumb", HandLandmarks.THUMB_CMC),
            Finger("Index", HandLandmarks.INDEX_MCP),
            Finger("Middle", HandLandmarks.MIDDLE_MCP),
            Finger("Ring", HandLandmarks.RING_MCP),
            Finger("Pinky", HandLandmarks.PINKY_MCP),
        )
        val limbs = listOf(
            Limb("leftUpperArm", "leftLowerArm", BodyLandmarks.LEFT_SHOULDER, BodyLandmarks.LEFT_ELBOW, 1.9f),
            Limb("leftLowerArm", "leftHand", BodyLandmarks.LEFT_ELBOW, BodyLandmarks.LEFT_WRIST, 1.9f),
            Limb("rightUpperArm", "rightLowerArm", BodyLandmarks.RIGHT_SHOULDER, BodyLandmarks.RIGHT_ELBOW, 1.9f),
            Limb("rightLowerArm", "rightHand", BodyLandmarks.RIGHT_ELBOW, BodyLandmarks.RIGHT_WRIST, 1.9f),
            Limb("leftUpperLeg", "leftLowerLeg", BodyLandmarks.LEFT_HIP, BodyLandmarks.LEFT_KNEE, 0.85f),
            Limb("leftLowerLeg", "leftFoot", BodyLandmarks.LEFT_KNEE, BodyLandmarks.LEFT_ANKLE, 1.5f),
            Limb("rightUpperLeg", "rightLowerLeg", BodyLandmarks.RIGHT_HIP, BodyLandmarks.RIGHT_KNEE, 0.85f),
            Limb("rightLowerLeg", "rightFoot", BodyLandmarks.RIGHT_KNEE, BodyLandmarks.RIGHT_ANKLE, 1.5f),
        )
    }

    private fun applyArmPose(yaw: Float, roll: Float) {
        val sway = sin((yaw * 1.4f).toDouble()).toFloat() * 0.05f
        lowerUpperArm("left", sway)
        lowerUpperArm("right", -sway)
        val bend = Math.toRadians(-12.0).toFloat() + roll * 0.002f
        rotateBone("leftLowerArm", Mat4.rotationX(bend))
        rotateBone("rightLowerArm", Mat4.rotationX(bend))
    }

    private fun lowerUpperArm(side: String, sway: Float) {
        val upper = bones["${side}UpperArm"] ?: return
        transforms.setTransform(upper.instance, upper.base)
        val forearm = bones["${side}LowerArm"] ?: return
        if (transforms.getParent(forearm.instance) != upper.entity) return
        val x = forearm.base[12]
        val y = forearm.base[13]
        // Only adjust near-horizontal rest poses. Their local X directions
        // differ between rigs, including between VRM 0 and VRM 1 models.
        if (kotlin.math.abs(x) <= kotlin.math.abs(y) * 2f || kotlin.math.abs(x) < 0.001f) return
        val drop = Math.toRadians(if (x > 0f) -62.0 else 62.0).toFloat()
        rotateBone("${side}UpperArm", Mat4.multiply(Mat4.rotationZ(drop), Mat4.rotationX(sway)))
    }

    fun headHeight(): Float? = bones["head"]?.let { transforms.getWorldTransform(it.instance, rotation)[13] }

    private fun rotateBone(key: String, delta: FloatArray) {
        val bone = bones[key] ?: return
        // Local transform composition: base * delta.
        Mat4.multiply(bone.base, delta, rotation)
        transforms.setTransform(bone.instance, rotation)
    }

    private fun applyMorphs(expression: FaceExpression) {
        if (morphs.isEmpty()) return
        for (set in morphs) {
            val weights = set.weights
            java.util.Arrays.fill(weights, 0f)
            if (set.blinkLeft >= 0) weights[set.blinkLeft] = expression.blinkLeft
            if (set.blinkRight >= 0) {
                weights[set.blinkRight] = maxOf(weights[set.blinkRight], expression.blinkRight)
            }
            if (set.jaw >= 0) weights[set.jaw] = expression.jawOpen
            if (set.smile >= 0) weights[set.smile] = expression.smile
            val instance = renderables.getInstance(set.entity)
            if (instance != 0) {
                runCatching { renderables.setMorphWeights(instance, weights, 0) }
            }
        }
    }

    /**
     * Cheap idle animation used when the model ships no animation clips.
     * Rotating the chest a little avoids the "statue" look.
     */
    fun applyIdle(timeSeconds: Float) {
        val breath = sin(timeSeconds * 1.35f)
        rotateBone("chest", Mat4.rotationX(breath * 0.012f))
        rotateBone("spine", Mat4.rotationZ(breath * 0.008f))
    }

    fun hasMorphs(): Boolean = morphs.isNotEmpty()

}
