package dev.liminspace.engine.avatar.render

import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

internal data class Direction(val x: Float, val y: Float, val z: Float) {
    fun dot(other: Direction) = x * other.x + y * other.y + z * other.z
    fun cross(other: Direction) = Direction(
        y * other.z - z * other.y,
        z * other.x - x * other.z,
        x * other.y - y * other.x,
    )
    operator fun div(value: Float) = Direction(x / value, y / value, z / value)
    fun normalized(): Direction? {
        val length = sqrt(dot(this))
        return if (length.isFinite() && length > 1e-6f) this / length else null
    }
}

/** Minimal column-major 4x4 helpers for glTF/Filament transforms. */
internal object Mat4 {

    fun identity(): FloatArray = FloatArray(16).also {
        it[0] = 1f
        it[5] = 1f
        it[10] = 1f
        it[15] = 1f
    }

    /** out = a * b (column-major, glTF convention). */
    fun multiply(a: FloatArray, b: FloatArray, out: FloatArray = FloatArray(16)): FloatArray {
        for (column in 0 until 4) {
            for (row in 0 until 4) {
                var value = 0f
                for (k in 0 until 4) {
                    value += a[k * 4 + row] * b[column * 4 + k]
                }
                out[column * 4 + row] = value
            }
        }
        return out
    }

    fun rotationX(radians: Float): FloatArray {
        val c = kotlin.math.cos(radians)
        val s = kotlin.math.sin(radians)
        return identity().also {
            it[5] = c
            it[6] = s
            it[9] = -s
            it[10] = c
        }
    }

    fun rotationY(radians: Float): FloatArray {
        val c = kotlin.math.cos(radians)
        val s = kotlin.math.sin(radians)
        return identity().also {
            it[0] = c
            it[2] = -s
            it[8] = s
            it[10] = c
        }
    }

    fun rotationZ(radians: Float): FloatArray {
        val c = kotlin.math.cos(radians)
        val s = kotlin.math.sin(radians)
        return identity().also {
            it[0] = c
            it[1] = s
            it[4] = -s
            it[5] = c
        }
    }

    fun scale(x: Float, y: Float, z: Float): FloatArray = identity().also {
        it[0] = x
        it[5] = y
        it[10] = z
    }

    fun translation(x: Float, y: Float, z: Float): FloatArray = identity().also {
        it[12] = x
        it[13] = y
        it[14] = z
    }

    fun transformDirection(matrix: FloatArray, direction: Direction) = Direction(
        matrix[0] * direction.x + matrix[4] * direction.y + matrix[8] * direction.z,
        matrix[1] * direction.x + matrix[5] * direction.y + matrix[9] * direction.z,
        matrix[2] * direction.x + matrix[6] * direction.y + matrix[10] * direction.z,
    )

    fun inverseDirection(matrix: FloatArray, direction: Direction): Direction? {
        val x = Direction(matrix[0], matrix[1], matrix[2])
        val y = Direction(matrix[4], matrix[5], matrix[6])
        val z = Direction(matrix[8], matrix[9], matrix[10])
        val yz = y.cross(z)
        val determinant = x.dot(yz)
        if (!determinant.isFinite() || determinant == 0f) return null
        return Direction(yz.dot(direction), z.cross(x).dot(direction), x.cross(y).dot(direction)) / determinant
    }

    fun axisRotation(axis: Direction, angle: Float): FloatArray {
        val (x, y, z) = axis
        val c = cos(angle)
        val s = sin(angle)
        val t = 1f - c
        return floatArrayOf(
            c + x * x * t, y * x * t + z * s, z * x * t - y * s, 0f,
            x * y * t - z * s, c + y * y * t, z * y * t + x * s, 0f,
            x * z * t + y * s, y * z * t - x * s, c + z * z * t, 0f,
            0f, 0f, 0f, 1f,
        )
    }

    fun swing(from: Direction, to: Direction, maxAngle: Float): FloatArray? {
        val rest = from.normalized() ?: return null
        val target = to.normalized() ?: return null
        val alignment = rest.dot(target).coerceIn(-1f, 1f)
        // Opposite directions have no unique swing axis. Leave the fallback pose in place.
        val axis = rest.cross(target).normalized() ?: return if (alignment > 0f) identity() else null
        val angle = acos(alignment).coerceAtMost(maxAngle)
        return axisRotation(axis, angle)
    }

    /** Euler rotation applied as Y * X * Z, the intuitive order for head motion. */
    fun headRotation(yawRad: Float, pitchRad: Float, rollRad: Float): FloatArray {
        val ry = rotationY(yawRad)
        val rx = rotationX(pitchRad)
        val rz = rotationZ(rollRad)
        return multiply(multiply(ry, rx), rz)
    }
}
