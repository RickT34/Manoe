package io.droidbox.agent

/** Row-major Android Matrix values for the already stretched TextureView content. */
internal fun previewTransform(
    bufferWidth: Int, bufferHeight: Int, sensorDegrees: Int,
    viewWidth: Int, viewHeight: Int, displayRotation: Int
): FloatArray {
    require(bufferWidth > 0 && bufferHeight > 0 && viewWidth > 0 && viewHeight > 0)
    require(displayRotation in 0..3)

    // Camera2 has already oriented the texture for the natural display, including
    // front-camera mirroring. Sensor orientation affects only the upright dimensions.
    val swap = sensorDegrees % 180 != 0
    val uprightWidth = if (swap) bufferHeight else bufferWidth
    val uprightHeight = if (swap) bufferWidth else bufferHeight
    val w = viewWidth.toFloat()
    val h = viewHeight.toFloat()
    val sideways = displayRotation % 2 != 0
    val crop = maxOf(
        (if (sideways) h else w) / uprightWidth,
        (if (sideways) w else h) / uprightHeight
    )
    // Undo TextureView's independent stretch on each axis, then apply the same
    // crop factor to both. Rotate by the inverse display turn about the view center.
    val sx = uprightWidth * crop / w
    val sy = uprightHeight * crop / h
    val cx = w / 2
    val cy = h / 2
    fun centered(a: Float, b: Float, c: Float, d: Float) = floatArrayOf(
        a, b, cx - a * cx - b * cy,
        c, d, cy - c * cx - d * cy,
        0f, 0f, 1f
    )
    return when (displayRotation) {
        0 -> centered(sx, 0f, 0f, sy)
        1 -> centered(0f, sy, -sx, 0f)
        2 -> centered(-sx, 0f, 0f, -sy)
        else -> centered(0f, -sy, sx, 0f)
    }
}
