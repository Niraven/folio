package dev.kiri.ui

import dev.kiri.protocol.PointerEvent
import dev.kiri.protocol.PointerKind
import org.junit.Assert.*
import org.junit.Test

class SurfaceTouchControllerTest {
    private val events = mutableListOf<PointerEvent>()
    private val controller = SurfaceTouchController(sink = { events += it })

    private fun pt(id: Int, x: Float, y: Float) = SurfaceTouchController.TouchPoint(id, x, y)

    @Test fun directTapEmitsMoveThenLeftClickAtNormalizedCoordinates() {
        controller.onTouch(SurfaceTouchController.Action.DOWN, listOf(pt(0, 500f, 250f)), 0, 100L, 1000, 1000)
        assertTrue(events.isEmpty())
        controller.onTouch(SurfaceTouchController.Action.UP, listOf(pt(0, 500f, 250f)), 0, 160L, 1000, 1000)
        assertEquals(
            listOf(PointerKind.MOVE_ABSOLUTE, PointerKind.LEFT_DOWN, PointerKind.LEFT_UP),
            events.map { it.kind }
        )
        events.forEach {
            assertEquals(0.5f, it.xNorm, 0.001f)
            assertEquals(0.25f, it.yNorm, 0.001f)
        }
    }

    @Test fun directLongPressEmitsRightClick() {
        controller.onTouch(SurfaceTouchController.Action.DOWN, listOf(pt(0, 400f, 600f)), 0, 100L, 1000, 1000)
        controller.onTouch(SurfaceTouchController.Action.UP, listOf(pt(0, 400f, 600f)), 0, 620L, 1000, 1000)
        assertEquals(
            listOf(PointerKind.MOVE_ABSOLUTE, PointerKind.RIGHT_DOWN, PointerKind.RIGHT_UP),
            events.map { it.kind }
        )
    }

    @Test fun twoFingerScrollEmitsScrollWithoutStrayLeftClick() {
        controller.onTouch(SurfaceTouchController.Action.DOWN, listOf(pt(0, 300f, 500f)), 0, 100L, 1000, 1000)
        controller.onTouch(
            SurfaceTouchController.Action.POINTER_DOWN,
            listOf(pt(0, 300f, 500f), pt(1, 500f, 500f)),
            1, 130L, 1000, 1000
        )
        controller.onTouch(
            SurfaceTouchController.Action.MOVE,
            listOf(pt(0, 300f, 440f), pt(1, 500f, 440f)),
            0, 150L, 1000, 1000
        )
        controller.onTouch(SurfaceTouchController.Action.POINTER_UP, listOf(pt(0, 300f, 440f), pt(1, 500f, 440f)), 1, 170L, 1000, 1000)
        controller.onTouch(SurfaceTouchController.Action.UP, listOf(pt(0, 300f, 440f)), 0, 180L, 1000, 1000)

        assertTrue(events.none { it.kind == PointerKind.LEFT_DOWN || it.kind == PointerKind.RIGHT_DOWN })
        assertTrue(events.any { it.kind == PointerKind.SCROLL && it.dy < 0f })
    }

    @Test fun twoFingerTapEmitsRightClick() {
        controller.onTouch(SurfaceTouchController.Action.DOWN, listOf(pt(0, 300f, 500f)), 0, 100L, 1000, 1000)
        controller.onTouch(
            SurfaceTouchController.Action.POINTER_DOWN,
            listOf(pt(0, 300f, 500f), pt(1, 500f, 500f)),
            1, 120L, 1000, 1000
        )
        controller.onTouch(
            SurfaceTouchController.Action.POINTER_UP,
            listOf(pt(0, 300f, 500f), pt(1, 500f, 500f)),
            1, 180L, 1000, 1000
        )
        controller.onTouch(SurfaceTouchController.Action.UP, listOf(pt(0, 300f, 500f)), 0, 190L, 1000, 1000)

        assertEquals(
            listOf(PointerKind.MOVE_ABSOLUTE, PointerKind.RIGHT_DOWN, PointerKind.RIGHT_UP),
            events.map { it.kind }
        )
        assertEquals(0.4f, events[0].xNorm, 0.001f)
    }

    @Test fun twoFingerPinchEmitsZoomSteps() {
        controller.onTouch(SurfaceTouchController.Action.DOWN, listOf(pt(0, 400f, 500f)), 0, 100L, 1000, 1000)
        controller.onTouch(
            SurfaceTouchController.Action.POINTER_DOWN,
            listOf(pt(0, 400f, 500f), pt(1, 500f, 500f)),
            1, 110L, 1000, 1000
        )
        controller.onTouch(
            SurfaceTouchController.Action.MOVE,
            listOf(pt(0, 350f, 500f), pt(1, 550f, 500f)),
            0, 260L, 1000, 1000
        )
        assertTrue(events.any { it.kind == PointerKind.PINCH && it.dy > 0f })
    }

    @Test fun trackpadClicksUseCurrentCursorSentinelAfterMovement() {
        controller.onTouch(SurfaceTouchController.Action.DOWN, listOf(pt(0, 400f, 600f)), 0, 100, 1000, 1000)
        controller.onTouch(SurfaceTouchController.Action.UP, listOf(pt(0, 400f, 600f)), 0, 150, 1000, 1000)
        controller.mode = SurfaceInputMode.TRACKPAD
        controller.onTouch(SurfaceTouchController.Action.DOWN, listOf(pt(0, 100f, 100f)), 0, 500, 1000, 1000)
        controller.onTouch(SurfaceTouchController.Action.MOVE, listOf(pt(0, 140f, 120f)), 0, 520, 1000, 1000)
        controller.onTouch(SurfaceTouchController.Action.UP, listOf(pt(0, 140f, 120f)), 0, 540, 1000, 1000)
        controller.onTouch(SurfaceTouchController.Action.DOWN, listOf(pt(0, 100f, 100f)), 0, 900, 1000, 1000)
        controller.onTouch(SurfaceTouchController.Action.UP, listOf(pt(0, 100f, 100f)), 0, 920, 1000, 1000)
        val click = events.takeLast(2)
        assertEquals(listOf(PointerKind.LEFT_DOWN, PointerKind.LEFT_UP), click.map { it.kind })
        click.forEach {
            assertEquals(-1f, it.xNorm, 0.0001f)
            assertEquals(-1f, it.yNorm, 0.0001f)
        }
    }

    @Test fun trackpadRightClickAndDragCancelUseCurrentCursorSentinel() {
        controller.mode = SurfaceInputMode.TRACKPAD
        controller.onTouch(SurfaceTouchController.Action.DOWN, listOf(pt(0, 100f, 100f)), 0, 100, 1000, 1000)
        controller.onTouch(SurfaceTouchController.Action.UP, listOf(pt(0, 100f, 100f)), 0, 120, 1000, 1000)
        controller.onTouch(SurfaceTouchController.Action.DOWN, listOf(pt(0, 100f, 100f)), 0, 150, 1000, 1000)
        controller.onTouch(SurfaceTouchController.Action.MOVE, listOf(pt(0, 140f, 120f)), 0, 160, 1000, 1000)
        controller.onTouch(SurfaceTouchController.Action.POINTER_DOWN, listOf(pt(0, 140f, 120f), pt(1, 180f, 120f)), 1, 170, 1000, 1000)
        controller.onTouch(SurfaceTouchController.Action.POINTER_UP, listOf(pt(0, 140f, 120f), pt(1, 180f, 120f)), 1, 190, 1000, 1000)
        events.takeLast(3).forEach {
            assertEquals(-1f, it.xNorm, 0.0001f)
            assertEquals(-1f, it.yNorm, 0.0001f)
        }
        assertEquals(listOf(PointerKind.LEFT_UP, PointerKind.RIGHT_DOWN, PointerKind.RIGHT_UP), events.takeLast(3).map { it.kind })
        controller.onTouch(SurfaceTouchController.Action.UP, listOf(pt(0, 140f, 120f)), 0, 200, 1000, 1000)
        controller.onTouch(SurfaceTouchController.Action.DOWN, listOf(pt(0, 100f, 100f)), 0, 500, 1000, 1000)
        controller.onTouch(SurfaceTouchController.Action.UP, listOf(pt(0, 100f, 100f)), 0, 520, 1000, 1000)
        controller.onTouch(SurfaceTouchController.Action.DOWN, listOf(pt(0, 100f, 100f)), 0, 550, 1000, 1000)
        controller.cancel()
        assertEquals(PointerKind.LEFT_UP, events.last().kind)
        assertEquals(-1f, events.last().xNorm, 0.0001f)
        assertEquals(-1f, events.last().yNorm, 0.0001f)
    }

    @Test fun switchingModesReleasesDirectDragAndClearsDoubleTapHistory() {
        controller.onTouch(SurfaceTouchController.Action.DOWN, listOf(pt(0, 200f, 300f)), 0, 100, 1000, 1000)
        controller.onTouch(SurfaceTouchController.Action.MOVE, listOf(pt(0, 400f, 500f)), 0, 110, 1000, 1000)
        assertEquals(
            listOf(PointerKind.MOVE_ABSOLUTE, PointerKind.LEFT_DOWN, PointerKind.MOVE_ABSOLUTE),
            events.map { it.kind }
        )
        controller.mode = SurfaceInputMode.TRACKPAD
        assertEquals(PointerKind.LEFT_UP, events.last().kind)
        assertEquals(0.4f, events.last().xNorm, 0.0001f)
        assertEquals(0.5f, events.last().yNorm, 0.0001f)
        controller.onTouch(SurfaceTouchController.Action.DOWN, listOf(pt(0, 100f, 100f)), 0, 200, 1000, 1000)
        controller.onTouch(SurfaceTouchController.Action.UP, listOf(pt(0, 100f, 100f)), 0, 220, 1000, 1000)
        controller.mode = SurfaceInputMode.DIRECT
        controller.mode = SurfaceInputMode.TRACKPAD
        events.clear()
        controller.onTouch(SurfaceTouchController.Action.DOWN, listOf(pt(0, 100f, 100f)), 0, 230, 1000, 1000)
        assertTrue(events.isEmpty())
        controller.onTouch(SurfaceTouchController.Action.UP, listOf(pt(0, 100f, 100f)), 0, 240, 1000, 1000)
        assertEquals(listOf(PointerKind.LEFT_DOWN, PointerKind.LEFT_UP), events.map { it.kind })
        events.forEach {
            assertEquals(-1f, it.xNorm, 0.0001f)
            assertEquals(-1f, it.yNorm, 0.0001f)
        }
    }

    @Test fun trackpadScrollPinchAndDragReleaseUseCurrentCursorSentinel() {
        controller.mode = SurfaceInputMode.TRACKPAD
        controller.onTouch(SurfaceTouchController.Action.DOWN, listOf(pt(0, 100f, 100f)), 0, 100, 1000, 1000)
        controller.onTouch(SurfaceTouchController.Action.POINTER_DOWN, listOf(pt(0, 100f, 100f), pt(1, 200f, 100f)), 1, 110, 1000, 1000)
        controller.onTouch(SurfaceTouchController.Action.MOVE, listOf(pt(0, 100f, 140f), pt(1, 200f, 140f)), 0, 120, 1000, 1000)
        assertEquals(PointerKind.SCROLL, events.last().kind)
        assertEquals(-1f, events.last().xNorm, 0.0001f)
        assertEquals(-1f, events.last().yNorm, 0.0001f)
        controller.onTouch(SurfaceTouchController.Action.POINTER_UP, listOf(pt(0, 100f, 140f), pt(1, 200f, 140f)), 1, 130, 1000, 1000)
        controller.onTouch(SurfaceTouchController.Action.UP, listOf(pt(0, 100f, 140f)), 0, 140, 1000, 1000)
        controller.onTouch(SurfaceTouchController.Action.DOWN, listOf(pt(0, 400f, 500f)), 0, 200, 1000, 1000)
        controller.onTouch(SurfaceTouchController.Action.POINTER_DOWN, listOf(pt(0, 400f, 500f), pt(1, 500f, 500f)), 1, 210, 1000, 1000)
        controller.onTouch(SurfaceTouchController.Action.MOVE, listOf(pt(0, 350f, 500f), pt(1, 550f, 500f)), 0, 360, 1000, 1000)
        assertEquals(PointerKind.PINCH, events.last().kind)
        assertEquals(-1f, events.last().xNorm, 0.0001f)
        assertEquals(-1f, events.last().yNorm, 0.0001f)
        controller.onTouch(SurfaceTouchController.Action.UP, listOf(pt(0, 350f, 500f)), 0, 370, 1000, 1000)
        controller.onTouch(SurfaceTouchController.Action.DOWN, listOf(pt(0, 100f, 100f)), 0, 500, 1000, 1000)
        controller.onTouch(SurfaceTouchController.Action.UP, listOf(pt(0, 100f, 100f)), 0, 520, 1000, 1000)
        controller.onTouch(SurfaceTouchController.Action.DOWN, listOf(pt(0, 100f, 100f)), 0, 550, 1000, 1000)
        controller.onTouch(SurfaceTouchController.Action.MOVE, listOf(pt(0, 140f, 120f)), 0, 560, 1000, 1000)
        controller.onTouch(SurfaceTouchController.Action.UP, listOf(pt(0, 140f, 120f)), 0, 570, 1000, 1000)
        assertEquals(PointerKind.LEFT_UP, events.last().kind)
        assertEquals(-1f, events.last().xNorm, 0.0001f)
        assertEquals(-1f, events.last().yNorm, 0.0001f)
    }

    @Test fun trackpadModeEmitsRelativeMoveAndTapClick() {
        controller.mode = SurfaceInputMode.TRACKPAD
        controller.onTouch(SurfaceTouchController.Action.DOWN, listOf(pt(0, 200f, 200f)), 0, 100L, 1000, 1000)
        controller.onTouch(SurfaceTouchController.Action.MOVE, listOf(pt(0, 240f, 220f)), 0, 120L, 1000, 1000)
        controller.onTouch(SurfaceTouchController.Action.UP, listOf(pt(0, 240f, 220f)), 0, 150L, 1000, 1000)

        assertEquals(listOf(PointerKind.MOVE_RELATIVE), events.map { it.kind })
        assertTrue(events[0].dx > 0f && events[0].dy > 0f)

        events.clear()
        controller.onTouch(SurfaceTouchController.Action.DOWN, listOf(pt(0, 200f, 200f)), 0, 300L, 1000, 1000)
        controller.onTouch(SurfaceTouchController.Action.UP, listOf(pt(0, 200f, 200f)), 0, 540L, 1000, 1000)
        assertEquals(listOf(PointerKind.LEFT_DOWN, PointerKind.LEFT_UP), events.map { it.kind })
        events.forEach {
            assertEquals(-1f, it.xNorm, 0.0001f)
            assertEquals(-1f, it.yNorm, 0.0001f)
        }
    }

    @Test fun zoomedTrackpadTwoFingerDragScrollsMacWhileDirectPansLocally() {
        val localEvents = mutableListOf<PointerEvent>()
        var viewportPans = 0
        var viewportPinches = 0
        val zoomedController = SurfaceTouchController(
            sink = { localEvents += it },
            isZoomed = { true },
            onViewportGesture = { scale, _, _, _, _ ->
                if (scale != 1f) viewportPinches++ else viewportPans++
            },
            density = 3f
        )

        // Trackpad mode while zoomed: two-finger drag scrolls Mac, does NOT pan locally.
        zoomedController.mode = SurfaceInputMode.TRACKPAD
        zoomedController.onTouch(SurfaceTouchController.Action.DOWN, listOf(pt(0, 300f, 500f)), 0, 100L, 1000, 1000)
        zoomedController.onTouch(
            SurfaceTouchController.Action.POINTER_DOWN,
            listOf(pt(0, 300f, 500f), pt(1, 500f, 500f)),
            1, 110L, 1000, 1000
        )
        zoomedController.onTouch(
            SurfaceTouchController.Action.MOVE,
            listOf(pt(0, 300f, 440f), pt(1, 500f, 440f)),
            0, 120L, 1000, 1000
        )
        zoomedController.onTouch(SurfaceTouchController.Action.UP, listOf(pt(0, 300f, 440f)), 0, 130L, 1000, 1000)
        assertEquals(0, viewportPans)
        assertTrue(localEvents.any { it.kind == PointerKind.SCROLL && it.dy < 0f })

        // Trackpad mode while zoomed: two-finger pinch still zooms locally without a snap jump on trigger.
        localEvents.clear()
        zoomedController.onTouch(SurfaceTouchController.Action.DOWN, listOf(pt(0, 300f, 500f)), 0, 200L, 1000, 1000)
        zoomedController.onTouch(
            SurfaceTouchController.Action.POINTER_DOWN,
            listOf(pt(0, 300f, 500f), pt(1, 500f, 500f)),
            1, 210L, 1000, 1000
        )
        zoomedController.onTouch(
            SurfaceTouchController.Action.MOVE,
            listOf(pt(0, 250f, 500f), pt(1, 550f, 500f)),
            0, 220L, 1000, 1000
        )
        assertEquals(0, viewportPinches)
        zoomedController.onTouch(
            SurfaceTouchController.Action.MOVE,
            listOf(pt(0, 220f, 500f), pt(1, 580f, 500f)),
            0, 230L, 1000, 1000
        )
        zoomedController.onTouch(SurfaceTouchController.Action.UP, listOf(pt(0, 220f, 500f)), 0, 240L, 1000, 1000)
        assertTrue(viewportPinches > 0)
        assertTrue(localEvents.isEmpty())

        // Direct mode while zoomed: two-finger drag pans locally.
        zoomedController.mode = SurfaceInputMode.DIRECT
        zoomedController.onTouch(SurfaceTouchController.Action.DOWN, listOf(pt(0, 300f, 500f)), 0, 300L, 1000, 1000)
        zoomedController.onTouch(
            SurfaceTouchController.Action.POINTER_DOWN,
            listOf(pt(0, 300f, 500f), pt(1, 500f, 500f)),
            1, 310L, 1000, 1000
        )
        zoomedController.onTouch(
            SurfaceTouchController.Action.MOVE,
            listOf(pt(0, 300f, 440f), pt(1, 500f, 440f)),
            0, 320L, 1000, 1000
        )
        zoomedController.onTouch(SurfaceTouchController.Action.UP, listOf(pt(0, 300f, 440f)), 0, 330L, 1000, 1000)
        assertTrue(viewportPans > 0)
        assertTrue(localEvents.isEmpty())
    }

    @Test fun zoomedDirectPanBackNearOriginDoesNotLeakScroll() {
        val localEvents = mutableListOf<PointerEvent>()
        val panDeltas = mutableListOf<Pair<Float, Float>>()
        val zoomedController = SurfaceTouchController(
            sink = { localEvents += it },
            isZoomed = { true },
            onViewportGesture = { _, _, _, panDx, panDy -> panDeltas += panDx to panDy },
            density = 3f
        )
        zoomedController.mode = SurfaceInputMode.DIRECT
        zoomedController.onTouch(SurfaceTouchController.Action.DOWN, listOf(pt(0, 300f, 500f)), 0, 100L, 1000, 1000)
        zoomedController.onTouch(
            SurfaceTouchController.Action.POINTER_DOWN,
            listOf(pt(0, 300f, 500f), pt(1, 500f, 500f)),
            1, 110L, 1000, 1000
        )
        // Pan away beyond slop (60px >= 24px).
        zoomedController.onTouch(
            SurfaceTouchController.Action.MOVE,
            listOf(pt(0, 300f, 440f), pt(1, 500f, 440f)),
            0, 120L, 1000, 1000
        )
        // Pan back within slop of the original midpoint (totalPan = 2px < 24px).
        zoomedController.onTouch(
            SurfaceTouchController.Action.MOVE,
            listOf(pt(0, 300f, 498f), pt(1, 500f, 498f)),
            0, 130L, 1000, 1000
        )
        zoomedController.onTouch(SurfaceTouchController.Action.UP, listOf(pt(0, 300f, 498f)), 0, 140L, 1000, 1000)

        assertEquals(2, panDeltas.size)
        assertEquals(-60f, panDeltas[0].second, 0.01f)
        assertEquals(58f, panDeltas[1].second, 0.01f)
        assertTrue(localEvents.isEmpty())
    }

    @Test fun liftingAndReplacingSecondFingerReanchorsWithoutJump() {
        val localEvents = mutableListOf<PointerEvent>()
        val gestures = mutableListOf<Triple<Float, Float, Float>>()
        val zoomedController = SurfaceTouchController(
            sink = { localEvents += it },
            isZoomed = { true },
            onViewportGesture = { scale, _, _, panDx, panDy -> gestures += Triple(scale, panDx, panDy) },
            density = 3f
        )
        zoomedController.mode = SurfaceInputMode.DIRECT
        zoomedController.onTouch(SurfaceTouchController.Action.DOWN, listOf(pt(0, 300f, 500f)), 0, 100L, 1000, 1000)
        zoomedController.onTouch(
            SurfaceTouchController.Action.POINTER_DOWN,
            listOf(pt(0, 300f, 500f), pt(1, 500f, 500f)),
            1, 110L, 1000, 1000
        )
        zoomedController.onTouch(
            SurfaceTouchController.Action.MOVE,
            listOf(pt(0, 300f, 440f), pt(1, 500f, 440f)),
            0, 120L, 1000, 1000
        )
        // Lift 2nd finger, then re-place far away.
        zoomedController.onTouch(
            SurfaceTouchController.Action.POINTER_UP,
            listOf(pt(0, 300f, 440f), pt(1, 500f, 440f)),
            1, 130L, 1000, 1000
        )
        zoomedController.onTouch(
            SurfaceTouchController.Action.POINTER_DOWN,
            listOf(pt(0, 300f, 440f), pt(2, 700f, 800f)),
            1, 140L, 1000, 1000
        )
        // Move both fingers by (0, -10) after re-placing.
        zoomedController.onTouch(
            SurfaceTouchController.Action.MOVE,
            listOf(pt(0, 300f, 430f), pt(2, 700f, 790f)),
            0, 150L, 1000, 1000
        )
        zoomedController.onTouch(SurfaceTouchController.Action.UP, listOf(pt(0, 300f, 430f)), 0, 160L, 1000, 1000)

        assertEquals(2, gestures.size)
        val (scale, dx, dy) = gestures.last()
        assertEquals(1f, scale, 0.001f)
        assertEquals(0f, dx, 0.01f)
        assertEquals(-10f, dy, 0.01f)
        assertTrue(localEvents.isEmpty())
    }
}