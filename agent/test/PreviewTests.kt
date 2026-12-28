package io.droidbox.agent

import kotlin.math.abs
import kotlin.math.hypot

internal fun checkPreviewGeometry() {
    // The usual portrait phone and its mirrored front preview are both already upright.
    val identity = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
    for (sensor in listOf(90, 270)) {
        check(previewTransform(1280, 720, sensor, 720, 1280, 0).contentEquals(identity))
    }

    // Basis vectors in Android screen coordinates after inverse display rotation.
    val right = listOf(1 to 0, 0 to -1, -1 to 0, 0 to 1)
    val views = listOf(720 to 1280, 1280 to 720, 1080 to 1693, 1439 to 581, 601 to 601)
    for ((bw, bh) in listOf(1280 to 720, 1024 to 768)) {
        for (sensor in listOf(0, 90, 180, 270)) {
            val (uprightW, uprightH) = when (sensor) {
                90, 270 -> bh to bw
                else -> bw to bh
            }
            for ((w, h) in views) for (turn in listOf(0, 2, 1, 3)) {
                val m = previewTransform(bw, bh, sensor, w, h, turn)
                fun near(actual: Float, expected: Float) {
                    check(abs(actual - expected) < .001f) {
                        "buffer=$bw,$bh sensor=$sensor view=$w,$h rotation=$turn got $actual expected $expected"
                    }
                }
                // Compose the matrix with TextureView's initial fill of the entire view.
                val dx = m[0] * w / uprightW
                val dy = m[3] * w / uprightW
                val ex = m[1] * h / uprightH
                val ey = m[4] * h / uprightH
                val scale = hypot(dx, dy)
                check(scale > 0f)
                near(hypot(ex, ey), scale)
                val (x, y) = right[turn]
                near(dx, x * scale)
                near(dy, y * scale)
                near(ex, -y * scale)
                near(ey, x * scale)
                near(m[0] * w / 2 + m[1] * h / 2 + m[2], w / 2f)
                near(m[3] * w / 2 + m[4] * h / 2 + m[5], h / 2f)
                // No blank edges or unnecessary zoom: at least one dimension fits exactly.
                val excessX = abs(m[0]) * w + abs(m[1]) * h - w
                val excessY = abs(m[3]) * w + abs(m[4]) * h - h
                near(minOf(excessX, excessY), 0f)
            }
        }
    }
    println("Preview orientation and center-crop checks passed")
}
