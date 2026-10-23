package com.crawler.executor

/** Geometry only: the caller supplies an already-inset usable rectangle, in its local coordinate frame. */
internal object ExecutorOverlayGeometry {
    data class Placement(val x: Int, val y: Int, val width: Int, val height: Int, val bodyHeight: Int)

    /**
     * right/bottom are exclusive. An empty/inverted rectangle becomes a 1px rectangle at left/top.
     * Fixed header/actions consume height first; an oversized body is a viewport, never a clipped footer.
     * If the fixed area alone cannot fit, bodyHeight is zero and the caller may choose a compact layout.
     * snapToSide is for expand/collapse/viewport changes; pass false while the user is dragging.
     */
    fun fit(
        safeLeft: Int,
        safeTop: Int,
        safeRight: Int,
        safeBottom: Int,
        preferredWidth: Int,
        fixedHeight: Int,
        naturalBodyHeight: Int,
        requestedX: Int,
        requestedY: Int,
        dockRight: Boolean,
        snapToSide: Boolean,
    ): Placement {
        // Use Long before subtraction/addition: even malformed dimensions must not wrap around Int.
        val left = safeLeft.toLong()
        val top = safeTop.toLong()
        val availableWidth = (safeRight.toLong() - left).coerceAtLeast(1L)
        val availableHeight = (safeBottom.toLong() - top).coerceAtLeast(1L)
        val heightLimit = availableHeight.coerceAtMost(Int.MAX_VALUE.toLong())
        val width = preferredWidth.toLong().coerceIn(1L, availableWidth)
        val fixed = fixedHeight.toLong().coerceIn(0L, heightLimit)
        val body = naturalBodyHeight.toLong().coerceIn(0L, heightLimit - fixed)
        val height = (fixed + body).coerceAtLeast(1L)
        val rightmost = left + availableWidth - width
        val bottommost = top + availableHeight - height
        val x = if (snapToSide) {
            if (dockRight) rightmost else left
        } else requestedX.toLong().coerceIn(left, rightmost)
        val y = requestedY.toLong().coerceIn(top, bottommost)
        return Placement(
            x.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt(),
            y.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt(),
            width.toInt(), height.toInt(), body.toInt(),
        )
    }
}
