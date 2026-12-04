package io.github.gcbond.openhc.core.instrument

import io.github.gcbond.openhc.core.instrument.ThreeFingerSwipeDetector.Decision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Opening with the page held for the picture (OpenHC): the window goes up right after the front
 * message, and the page flips only once the host has its picture on the cluster — never earlier
 * than the factory's one-second gap after the front message, never much later either.
 */
class ClusterFlyHoldPageTest {

    private var now = 1_000L
    private val sent = mutableListOf<FlyCommand>()
    private val scheduled = mutableListOf<Pair<Long, () -> Unit>>()
    private val lines = mutableListOf<String>()
    private val order = mutableListOf<String>()

    private fun controller(preArmOnStream: Boolean = true) = ClusterFlyController(
        commands = { sent.add(it) },
        showWarning = { order.add("warning $it") },
        log = { lines.add(it) },
        clock = { now },
        postDelayed = { delay, action -> scheduled.add(delay to action) },
        onLayerOpened = { order.add("opened") },
        holdPageForPicture = true,
        onFrontSent = { order.add("front") },
        preArmOnStream = preArmOnStream,
    )

    /** Gesture at 1000: navigation and mode go out now, the front message is due at 2000. */
    private fun open(): ClusterFlyController {
        val controller = controller()
        controller.onGesture(Decision.FLY_LEFT)
        assertEquals(listOf(FlyCommand.NAV_ON, FlyCommand.NAV_MODE_ON), sent)
        // Posted: the front message (due at 2000) and the page's own due-time entry (due at 3000; it does not
        // flip until the picture is there).
        assertEquals(listOf(1_000L, 2_000L), scheduled.map { it.first })
        return controller
    }

    /** Runs the front message (due at 2000). */
    private fun sendFront() {
        now = 2_000L
        scheduled.removeAt(0).second()
        assertEquals(listOf(FlyCommand.NAV_ON, FlyCommand.NAV_MODE_ON, FlyCommand.NAV_FRONT), sent)
        assertEquals(listOf("front"), order)
    }

    @Test
    fun thePageFlipsOnceThePictureIsThere() {
        val controller = open()
        sendFront()

        // The picture is on the cluster half a second after the front message: still too early to flip.
        // Nothing new is posted; the entry due at 3000 does it.
        now = 2_500L
        controller.onPicturePrepared()
        assertFalse(sent.contains(FlyCommand.FLY_LEFT))
        assertEquals(listOf(2_000L), scheduled.map { it.first })

        now = 3_000L
        scheduled.removeAt(0).second()
        assertEquals(FlyCommand.FLY_LEFT, sent.last())
        assertTrue(lines.contains("fly.page prepared"))
        assertFalse(lines.contains("fly.page held"))
        // The page is proven open (the default witness): the host is told the layer is open.
        assertEquals("opened", order.last())
        assertEquals(FlyPhase.WAITING_FOR_VIDEO, controller.phase)
    }

    @Test
    fun anEarlyPictureStillWaitsForTheGap() {
        val controller = open()
        sendFront()

        // Reported at once: one second must still pass after the front message. Run the entry a millisecond
        // early and it must put itself back rather than flip.
        controller.onPicturePrepared()
        assertFalse(sent.contains(FlyCommand.FLY_LEFT))
        assertEquals(listOf(2_000L), scheduled.map { it.first })

        now = 2_999L
        scheduled.removeAt(0).second()
        assertFalse(sent.contains(FlyCommand.FLY_LEFT))
        assertEquals(listOf(1L), scheduled.map { it.first })

        now = 3_000L
        scheduled.removeAt(0).second()
        assertEquals(FlyCommand.FLY_LEFT, sent.last())
    }

    @Test
    fun withoutAPictureThePageFlipsAnyway() {
        val controller = open()
        sendFront()

        // The page's due time: no picture yet, so it is given a little longer.
        now = 3_000L
        scheduled.removeAt(0).second()
        assertFalse(sent.contains(FlyCommand.FLY_LEFT))
        assertTrue(lines.contains("fly.page held"))
        assertEquals(listOf(4_000L), scheduled.map { it.first })
        assertEquals(FlyPhase.ARMING, controller.phase)

        now = 7_000L
        scheduled.removeAt(0).second()
        assertEquals(FlyCommand.FLY_LEFT, sent.last())
        assertTrue(lines.contains("fly.page unprepared"))
        assertEquals("opened", order.last())
        assertEquals(FlyPhase.WAITING_FOR_VIDEO, controller.phase)
    }

    @Test
    fun aRightSwipeDuringTheHoldTakesItAllBack() {
        val controller = open()
        sendFront()
        now = 3_000L
        scheduled.removeAt(0).second()
        assertEquals(FlyPhase.ARMING, controller.phase)

        now = 3_500L
        controller.onGesture(Decision.FLY_RIGHT)
        assertEquals(FlyCommand.FLY_RIGHT, sent.last())
        assertEquals(FlyPhase.CLOSING, controller.phase)

        // The held page belongs to the opening that was cancelled: it must never go out.
        now = 20_000L
        scheduled.toList().forEach { it.second() }
        assertFalse(sent.contains(FlyCommand.FLY_LEFT))
        assertFalse(order.contains("opened"))
    }

    @Test
    fun aPictureThatComesLateDoesNotFlipASecondTime() {
        val controller = open()
        sendFront()
        now = 3_000L
        scheduled.removeAt(0).second()
        now = 3_100L
        controller.onPicturePrepared()
        assertEquals(FlyCommand.FLY_LEFT, sent.last())

        // The second report (the wait's own last chance) finds nothing held.
        now = 7_000L
        scheduled.toList().forEach { it.second() }
        assertEquals(1, sent.count { it == FlyCommand.FLY_LEFT })
    }

    @Test
    fun aPictureThatComesDuringTheWaitStartsTheWaitWithThePage() {
        val controller = open()
        sendFront()
        now = 3_000L
        scheduled.removeAt(0).second()
        assertEquals(FlyPhase.ARMING, controller.phase)

        // 2026-12-04 on the car: the window drew its first frame 0.9 s after the hold began. The page
        // went out with the picture, and the session stayed in ARMING until the deferred time — the
        // layer was open on the cluster and the host was never told.
        now = 3_400L
        controller.onPicturePrepared()
        assertEquals(FlyCommand.FLY_LEFT, sent.last())
        assertTrue(lines.contains("fly.page prepared"))
        assertEquals("opened", order.last())
        assertEquals(FlyPhase.WAITING_FOR_VIDEO, controller.phase)

        // The frame is already there: the mirror's report makes it a picture at once.
        now = 3_500L
        controller.onMirrorStarted()
        controller.onMirrorReady()
        assertEquals(FlyPhase.PUSHING, controller.phase)

        // The wait's own last chance finds nothing held and changes nothing.
        now = 7_000L
        scheduled.toList().forEach { it.second() }
        assertEquals(1, sent.count { it == FlyCommand.FLY_LEFT })
        assertEquals(FlyPhase.PUSHING, controller.phase)
    }

    @Test
    fun preArmSwitchedOnDuringAProjectionSendsTheStateAndTheSwipeFlipsWithThePicture() {
        // OpenHC starts without pre-arm: nothing goes to the cluster until a swipe.
        val controller = controller(preArmOnStream = false)
        controller.onCarPlayStarted()
        assertTrue(sent.isEmpty())
        assertTrue(scheduled.isEmpty())

        // The diagnostics page turns it on mid-projection (DiPlay's path): the navigation flag and mode go out
        // at once, the front message follows after the MCU gap.
        controller.setPreArmOnStream(true)
        assertEquals(listOf(FlyCommand.NAV_ON, FlyCommand.NAV_MODE_ON), sent)
        assertTrue(lines.contains("fly.prearm on"))
        assertEquals(1, scheduled.size)
        now = 1_000L + ClusterFlySequencer.MCU_GAP_MILLIS
        scheduled.removeAt(0).second()
        assertEquals(FlyCommand.NAV_FRONT, sent.last())
        // The pre-arm's front message does not put the window up: nothing is being shown yet.
        assertFalse(order.contains("front"))

        // The swipe needs no further command: the window is asked for at once (the page is held for the
        // picture), which is when the host hears "front".
        now += ClusterFlyGate.MIN_COMMAND_INTERVAL_MILLIS
        controller.onGesture(Decision.FLY_LEFT)
        assertTrue(order.contains("front"))
        assertFalse(sent.contains(FlyCommand.FLY_LEFT))
        assertEquals(FlyCommand.NAV_FRONT, sent.last())

        now += 300L
        controller.onPicturePrepared()
        assertEquals(FlyCommand.FLY_LEFT, sent.last())
        assertTrue(lines.contains("fly.page prepared"))
        assertEquals("opened", order.last())
        assertEquals(FlyPhase.WAITING_FOR_VIDEO, controller.phase)
    }

    @Test
    fun preArmSwitchedOffWhileIdleTakesTheStateBack() {
        val controller = controller(preArmOnStream = false)
        controller.onCarPlayStarted()
        controller.setPreArmOnStream(true)
        now = 1_000L + ClusterFlySequencer.MCU_GAP_MILLIS
        scheduled.removeAt(0).second()
        assertEquals(FlyCommand.NAV_FRONT, sent.last())

        // Off again with no page showing: mode, flag and front message are withdrawn, in that order.
        now += ClusterFlyGate.MIN_COMMAND_INTERVAL_MILLIS
        controller.setPreArmOnStream(false)
        assertEquals(listOf(FlyCommand.NAV_MODE_OFF, FlyCommand.NAV_OFF), sent.takeLast(2))
        assertTrue(lines.contains("fly.prearm off"))
        now += ClusterFlySequencer.MCU_GAP_MILLIS
        scheduled.removeAt(0).second()
        assertEquals(FlyCommand.NAV_BACK, sent.last())
        assertEquals(FlyPhase.IDLE, controller.phase)
        assertEquals(1, sent.count { it == FlyCommand.NAV_BACK })
    }
}
