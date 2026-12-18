package com.muse.app

import android.accessibilityservice.AccessibilityService
import android.app.Application
import android.app.KeyguardManager
import android.content.Intent
import android.os.Looper
import android.os.PowerManager
import android.view.MotionEvent
import android.view.WindowManager
import java.time.Duration
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowAccessibilityService
import org.robolectric.shadows.ShadowWindowManagerImpl

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
@Suppress("DEPRECATION")
class ScheduledWakeTest {
    private val app = RuntimeEnvironment.getApplication()
    private val power = shadowOf(app.getSystemService(PowerManager::class.java))
    private val keyguard = shadowOf(app.getSystemService(KeyguardManager::class.java))
    private val main = shadowOf(Looper.getMainLooper())

    @Test fun wakesOnlyAfterPrivateActivityIsVisibleAndPhoneIsReady() = runBlocking<Unit> {
        power.setIsInteractive(false)
        val request = WakeRequest()
        val result = async(start = CoroutineStart.UNDISPATCHED) { request.launch(app) }
        val intent = shadowOf(app).nextStartedActivity
        assertEquals(ScheduledWakeActivity::class.java.name, intent.component!!.className)
        assertEquals(request, WakeRequest.forIntent(intent))
        val controller = Robolectric.buildActivity(ScheduledWakeActivity::class.java, intent).create()
        assertTrue(request.startedDark)
        power.setIsInteractive(true)
        controller.start().resume().visible()
        main.idleFor(Duration.ofMillis(250))
        assertTrue(request.ready.isCompleted)
        controller.pause().stop().destroy()
        assertTrue(result.await())
        assertEquals(null, WakeRequest.forIntent(intent))
    }

    @Test fun blockedBackgroundLaunchExpiresAndLateIntentsAreRejected() = runBlocking<Unit> {
        power.setIsInteractive(false)
        val request = WakeRequest()
        assertFalse(request.launch(app, timeoutMillis = 60))
        val late = shadowOf(app).nextStartedActivity
        assertEquals(null, WakeRequest.forIntent(late))
        val controller = Robolectric.buildActivity(ScheduledWakeActivity::class.java, late).create()
        assertFalse(request.startedDark)
        controller.destroy()
    }

    @Test fun swipeOnlyScreenMustActuallyDismissBeforeRunning() = runBlocking<Unit> {
        power.setIsInteractive(false)
        keyguard.setKeyguardLocked(true)
        keyguard.setIsDeviceSecure(false)
        keyguard.setIsDeviceLocked(false)
        val request = WakeRequest()
        val result = async(start = CoroutineStart.UNDISPATCHED) { request.launch(app) }
        val intent = shadowOf(app).nextStartedActivity
        val controller = Robolectric.buildActivity(ScheduledWakeActivity::class.java, intent).create()
        power.setIsInteractive(true)
        controller.start().resume().visible()
        main.idle()
        assertFalse(request.ready.isCompleted)
        assertFalse(app.screenReady())
        keyguard.setKeyguardLocked(false)
        main.idleFor(Duration.ofMillis(250))
        assertTrue(request.ready.isCompleted)
        controller.pause().stop().destroy()
        assertTrue(result.await())
    }

    @Test fun secureLockIntroducedDuringLaunchCancelsWake() = runBlocking<Unit> {
        power.setIsInteractive(false)
        val request = WakeRequest()
        val result = async(start = CoroutineStart.UNDISPATCHED) { request.launch(app) }
        val intent = shadowOf(app).nextStartedActivity
        keyguard.setIsDeviceSecure(true)
        val controller = Robolectric.buildActivity(ScheduledWakeActivity::class.java, intent).create()
        assertFalse(result.await())
        assertFalse(request.startedDark)
        assertEquals(null, request.activity)
        controller.destroy()
    }

    @Test fun screenThatWasAlreadyOnDoesNotStartActivityOrArmRestore() = runBlocking<Unit> {
        power.setIsInteractive(true)
        val request = WakeRequest()
        assertTrue(request.launch(app))
        assertFalse(request.startedDark)
        assertEquals(null, shadowOf(app).nextStartedActivity)
        assertEquals(null, ScreenRestore.begin(request, true))
        assertEquals(null, WakeRequest.forIntent(Intent()))
    }

    @Test fun restoredOnceUnlessCancelledOrTakenOver() {
        power.setIsInteractive(true)
        val controller = Robolectric.buildService(MuseAccessibilityService::class.java).create()
        val service = controller.get()
        service.javaClass.getDeclaredMethod("onServiceConnected").apply { isAccessible = true }.invoke(service)
        val windows = Shadow.extract<ShadowWindowManagerImpl>(service.getSystemService(WindowManager::class.java))
        val actions = Shadow.extract<ShadowAccessibilityService>(service).globalActionsPerformed
        val request = WakeRequest().apply { startedDark = true }
        fun arm(): ScreenRestore {
            val guard = checkNotNull(ScreenRestore.begin(request, true))
            main.idle()
            return guard
        }
        try {
            assertEquals(null, ScreenRestore.begin(request, false))
            val taken = arm()
            val event = MotionEvent.obtain(0, 0, MotionEvent.ACTION_OUTSIDE, 0f, 0f, 0)
            windows.views.last().dispatchTouchEvent(event)
            event.recycle()
            main.idle()
            taken.finish(true)
            assertTrue(actions.isEmpty())
            val cancelled = arm()
            windows.views.last().performClick()
            cancelled.finish(true)
            assertTrue(actions.isEmpty())
            val stopped = arm()
            stopped.finish(false)
            assertTrue(actions.isEmpty())
            val ok = arm()
            ok.finish(true)
            ok.finish(true)
            assertEquals(listOf(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN), actions)
        } finally {
            service.onUnbind(Intent())
            controller.destroy()
        }
    }
}
