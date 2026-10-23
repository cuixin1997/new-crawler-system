package com.crawler.executor

import kotlin.random.Random

/** Production geometry only: no Android, real windows, device or network. */
object ExecutorOverlayGeometryRegression {
    private var checks = 0
    private fun verify(value: Boolean, message: String) { check(value) { message }; checks++ }

    @JvmStatic fun main(args: Array<String>) {
        fun fit(
            left: Int = 6, top: Int = 6, right: Int = 354, bottom: Int = 746,
            width: Int = 300, fixed: Int = 112, body: Int = 500,
            x: Int = 20, y: Int = 88, dockRight: Boolean = true, snap: Boolean = true,
        ) = ExecutorOverlayGeometry.fit(left, top, right, bottom, width, fixed, body, x, y, dockRight, snap)

        val portrait = fit()
        verify(portrait == ExecutorOverlayGeometry.Placement(54, 88, 300, 612, 500), "portrait retains natural body and right docking")
        val narrow = fit(right = 246)
        verify(narrow.width == 240 && narrow.x == 6, "expanded width fits a narrow usable viewport")
        val landscape = fit(right = 794, bottom = 354, x = portrait.x, y = portrait.y)
        verify(landscape == ExecutorOverlayGeometry.Placement(494, 6, 300, 348, 236), "landscape bounds body while keeping header/actions inside")
        verify(landscape.x != portrait.x, "right-docked overlay anchors to new right edge after rotation")
        val leftDocked = fit(right = 794, bottom = 354, x = 400, dockRight = false)
        verify(leftDocked.x == 6, "left docking survives viewport change")
        val dragging = fit(right = 794, bottom = 354, x = 237, snap = false)
        verify(dragging.x == 237, "drag movement is not snapped back to a screen edge")
        verify(fit(x = -1000, snap = false).x == 6 && fit(x = 1000, snap = false).x == 54, "dragged positions clamp at both horizontal edges")
        verify(fit(y = -1000).y == 6 && fit(y = 1000).y == 134, "vertical drag clamps around the entire visible panel")

        val insets = fit(left = 18, top = 32, right = 1062, bottom = 2168, x = 900, y = 88)
        verify(insets.x == 762 && insets.y == 88, "usable rectangle is respected without adding insets a second time")
        val hugeText = fit(bottom = 354, body = 2_000_000)
        verify(hugeText.bodyHeight == 236 && hugeText.height == 348, "large-font content gets a scroll viewport instead of hiding actions")
        val shortBody = fit(bottom = 354, body = 12)
        verify(shortBody.bodyHeight == 12 && shortBody.height == 124, "short details do not occupy unnecessary screen height")
        val bubble = fit(width = 56, fixed = 52, body = 0)
        verify(bubble.width == 56 && bubble.height == 52 && bubble.bodyHeight == 0, "collapsed bubble remains touch-bounded")
        val oversizedFixed = fit(bottom = 40, fixed = 112, body = 500)
        verify(oversizedFixed.height == 34 && oversizedFixed.bodyHeight == 0, "impossibly small height never yields a negative scroll area")
        val onePixel = fit(left = 7, top = 9, right = 8, bottom = 10, width = 0, fixed = -1, body = -2, x = -1, y = 200)
        verify(onePixel == ExecutorOverlayGeometry.Placement(7, 9, 1, 1, 0), "one-pixel viewport and negative measurements stay valid")
        val inverted = fit(left = 20, top = 30, right = -20, bottom = -30, fixed = Int.MAX_VALUE, body = Int.MAX_VALUE)
        verify(inverted == ExecutorOverlayGeometry.Placement(20, 30, 1, 1, 0), "invalid rectangle normalizes at its supplied origin")
        val extreme = fit(left = Int.MIN_VALUE, top = Int.MIN_VALUE, right = Int.MAX_VALUE, bottom = Int.MAX_VALUE,
            width = Int.MAX_VALUE, fixed = Int.MAX_VALUE, body = Int.MAX_VALUE, x = Int.MAX_VALUE, y = Int.MAX_VALUE)
        verify(extreme.width == Int.MAX_VALUE && extreme.height == Int.MAX_VALUE && extreme.bodyHeight == 0,
            "extreme coordinate subtraction and fixed/body sum do not overflow")
        verify(extreme.x == 0 && extreme.y == 0, "extreme right docking uses the actual safe edge without overflow")

        // Exercise realistic rotations, widths and text sizes; check invariants rather than mirroring the formula.
        val random = Random(20261023)
        repeat(20_000) {
            val left = random.nextInt(0, 150)
            val top = random.nextInt(0, 200)
            val right = left + random.nextInt(1, 2500)
            val bottom = top + random.nextInt(1, 2500)
            val fixed = random.nextInt(0, 600)
            val body = random.nextInt(0, 6000)
            val dock = random.nextBoolean()
            val snap = random.nextBoolean()
            val result = fit(left, top, right, bottom, random.nextInt(-50, 1500), fixed, body,
                random.nextInt(-1000, 4000), random.nextInt(-1000, 4000), dock, snap)
            verify(result.width in 1..right-left && result.height in 1..bottom-top, "window fits randomized viewport")
            verify(result.x >= left && result.x.toLong() + result.width <= right && result.y >= top && result.y.toLong() + result.height <= bottom,
                "window bounds remain within randomized safe rectangle")
            verify(result.bodyHeight in 0..body && result.bodyHeight <= result.height, "body viewport stays nonnegative and bounded")
            if (fixed <= bottom-top) verify(result.height >= fixed && result.bodyHeight <= bottom-top-fixed, "header/actions reserve their height")
            if (snap) verify(if (dock) result.x + result.width == right else result.x == left, "snap follows the requested docking side")
        }
        println("PASS: $checks overlay geometry checks including 20000 viewport/font/drag cases")
    }
}
