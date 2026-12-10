package dev.liminspace.engine.avatar.render

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.math.PI

class Mat4Test {
    @Test
    fun swingTracksSceneDirectionWithTurnedAndScaledParent() {
        val parent = Mat4.multiply(Mat4.rotationY(PI.toFloat()), Mat4.scale(2f, 3f, 4f))
        val desired = Direction(0f, -1f, 0f)
        val localTarget = checkNotNull(Mat4.inverseDirection(parent, desired))
        val rest = Direction(1f, 0f, 0f)
        val swing = checkNotNull(Mat4.swing(rest, localTarget, PI.toFloat()))
        val actual = checkNotNull(Mat4.transformDirection(parent, Mat4.transformDirection(swing, rest)).normalized())
        assertEquals(desired.x, actual.x, 0.0001f)
        assertEquals(desired.y, actual.y, 0.0001f)
        assertEquals(desired.z, actual.z, 0.0001f)
    }

    @Test
    fun matchingDirectionsPreserveRestAndUnusableDirectionsDoNotRotate() {
        val rest = Direction(1f, 0f, 0f)
        val matching = checkNotNull(Mat4.swing(rest, Direction(2f, 0f, 0f), 1f))
        assertEquals(rest, Mat4.transformDirection(matching, rest))
        assertNull(Mat4.swing(rest, Direction(0f, 0f, 0f), 1f))
        assertNull(Mat4.swing(rest, Direction(-1f, 0f, 0f), 1f))
    }
}
