package com.handsfree.probes

import android.Manifest.permission.*
import android.app.Notification
import android.content.Intent
import android.content.pm.ProviderInfo
import android.media.AudioManager
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.service.notification.StatusBarNotification
import android.telecom.Call
import android.telephony.*
import android.telephony.TelephonyManager.*
import java.time.Duration
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.shadows.ShadowSubscriptionManager.SubscriptionInfoBuilder
import org.robolectric.util.ReflectionHelpers

/** Private calls and screen-offs outside a run must leave no trace, in the database or in Downloads. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31])
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class BackgroundLoggingTest : ProbeTest() {
    private lateinit var downloads: TestDownloads
    private lateinit var phone: TelephonyManager
    private val audio get() = controller.audio.manager
    private val looper get() = shadowOf(Looper.getMainLooper())

    @Before fun setUp() {
        downloads = TestDownloads().also {
            it.attachInfo(app, ProviderInfo().apply { authority = MediaStore.AUTHORITY })
            ShadowContentResolver.registerProviderInternal(MediaStore.AUTHORITY, it)
        }
        phone = app.getSystemService(TelephonyManager::class.java)
        shadowOf(phone).setTelephonyManagerForSubscriptionId(4, phone)
        shadowOf(app.getSystemService(SubscriptionManager::class.java)).setActiveSubscriptionInfos(
            SubscriptionInfoBuilder.newBuilder().setId(4).buildSubscriptionInfo())
    }
    private fun settle() { looper.idle(); testScheduler.runCurrent(); looper.idle(); testScheduler.runCurrent() }
    private fun events() = runOnTestDispatcher { controller.repo.snapshot() }
    private fun grant(vararg permissions: String) = permissions.forEach {
        shadowOf(app).grantPermissions(it); controller.setConsent(it, true)
    }
    private fun screenOff() { app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF)); settle() }
    private fun mode(mode: Int) { audio.mode = mode; settle() }
    private fun callback() = shadowOf(phone).lastTelephonyCallback as TelephonyCallback.CallStateListener
    private fun assertSilent(action: () -> Unit) {
        settle()
        val before = events().size
        val writes = downloads.writes.get()
        action()
        settle()
        assertEquals(emptyList<String>(), events().drop(before).map { "${it.experimentId}/${it.step}/${it.event}/${it.value}" })
        assertEquals("nothing may reach the shared Downloads folder", writes, downloads.writes.get())
    }
    private fun privateCall() { mode(AudioManager.MODE_RINGTONE); mode(AudioManager.MODE_IN_CALL); mode(AudioManager.MODE_NORMAL) }

    @Test fun idleScreenOffAndCallsWriteNothing() = assertSilent { repeat(3) { screenOff() }; privateCall() }

    @Test fun idleScreenOffAfterAFinishedScreenOffMeasurementWritesNothing() {
        grant(RECORD_AUDIO)
        controller.start("T3", ProbeConfig(screenOffMeasurement = true))
        settle()
        controller.stop("user")
        assertSilent { screenOff() }
    }

    @Test fun phoneMonitoringEndsWithTheRunThatNeededIt() {
        grant(RECORD_AUDIO, READ_PHONE_STATE)
        controller.start("T10", ProbeConfig())
        testScheduler.runCurrent()
        val callback = callback()
        callback.onCallStateChanged(CALL_STATE_IDLE)
        testScheduler.advanceTimeBy(2_001)
        settle()
        assertTrue(controller.repo.lines.value.any { it.startsWith("T10 / session / assistant_not_ready") })
        assertFalse("the run ended, so the phone must not be monitored", controller.phones.isMonitoring)
        assertFalse(controller.hasActiveExperiment())
        // A callback that was already queued when monitoring stopped must not be recorded either.
        assertSilent { callback.onCallStateChanged(CALL_STATE_RINGING); callback.onCallStateChanged(CALL_STATE_OFFHOOK); privateCall() }
    }

    @Test fun ringingExperimentStillRecordsTheWholeCall() {
        controller.start("T1c", ProbeConfig())
        settle()
        privateCall()
        // Checked before events(), which runs the test scheduler until idle and so passes the five seconds.
        assertTrue("phone-state callbacks may still arrive", controller.hasActiveExperiment())
        val modes = events().filter { it.experimentId == "T1c" && it.step == "audio_mode" && it.event == "changed" }.map { it.value }
        assertEquals(listOf("1", "2", "0"), modes)
        assertTrue(events().any { it.step == "interruption" && "reason=audio_mode" in it.value })
        testScheduler.advanceTimeBy(5_001); settle()
        assertFalse("the measured call ended", controller.hasActiveExperiment())
        assertSilent { privateCall() }
    }

    @Test fun anArmedExperimentEndsByItselfAfterTenMinutes() {
        grant(RECORD_AUDIO, READ_PHONE_STATE, ANSWER_PHONE_CALLS)
        controller.start("T1b", ProbeConfig())
        settle()
        assertTrue(controller.screeningEnabled)
        looper.idleFor(Duration.ofMinutes(9)); settle()
        assertTrue(controller.screeningEnabled)
        looper.idleFor(Duration.ofMinutes(1)); settle()
        assertFalse(controller.screeningEnabled)
        assertFalse(controller.hasActiveExperiment())
        assertTrue(events().any { "reason=run_limit" in it.value })
        assertSilent { screenOff(); privateCall() }
    }

    @Test fun aCallThatWakesThePhoneAfterTheLimitIsNotRecorded() {
        controller.start("T1c", ProbeConfig())
        settle()
        assertSilent {
            // Deep sleep: the clock moves but timers do not run until the call wakes the phone.
            // One second late is the hard case: it must not pass for the timer's own, recorded ending.
            SystemClock.sleep(Duration.ofMinutes(10).toMillis() + 1_000)
            audio.mode = AudioManager.MODE_IN_CALL
            controller.interrupt("audio_mode")
            privateCall()
        }
        assertFalse(controller.hasActiveExperiment())
    }

    @Test fun anOverdueCaptureDoesNotLetTheCallThatEndedItBeRecorded() {
        grant(RECORD_AUDIO)
        controller.start("T3", ProbeConfig())
        testScheduler.advanceTimeBy(5_001); settle()
        controller.microphoneMeasurement = PcmMeasurement(3_000) { 0L } // Its worker has not finished yet.
        assertSilent {
            SystemClock.sleep(Duration.ofMinutes(10).toMillis())
            controller.interrupt("audio_mode")
        }
    }

    @Test fun anOverdueButtonTrialIgnoresTheNextKey() {
        controller.start("T11", ProbeConfig())
        settle()
        val key = Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(Intent.EXTRA_KEY_EVENT,
            android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_HEADSETHOOK))
        controller.integrations.button(key)
        assertEquals(1, events().count { it.experimentId == "T11" && it.event == "key" })
        assertSilent { SystemClock.sleep(Duration.ofMinutes(10).toMillis()); controller.integrations.button(key) }
    }

    @Test fun aQueuedSubscriptionChangeDoesNotRestartMonitoring() {
        grant(READ_PHONE_STATE)
        controller.phones.start("T1a")
        settle()
        val changed = PhoneMonitor::class.java.getDeclaredField("changed").apply { isAccessible = true }
            .get(controller.phones) as SubscriptionManager.OnSubscriptionsChangedListener
        controller.phones.stop()
        assertSilent { changed.onSubscriptionsChanged() }
        assertTrue(controller.phones.states.value.isEmpty())
    }

    @Test fun systemScreeningIsRecordedOnlyWhileT1bIsArmed() {
        // Not destroyed: Robolectric's screening shadow is not a ShadowService, so onDestroy() cannot run here.
        val service = Robolectric.buildService(ProbeScreeningService::class.java).create().get()
        val details = ReflectionHelpers.newInstance(Call.Details::class.java)
        fun screenings() = events().count { it.step == "screening" && it.event == "allow_response_ms" }
        assertSilent { service.onScreenCall(details) }
        assertEquals(0, screenings())
        grant(RECORD_AUDIO, READ_PHONE_STATE, ANSWER_PHONE_CALLS)
        controller.start("T1b", ProbeConfig())
        settle()
        service.onScreenCall(details)
        assertEquals(1, screenings())
    }

    @Test fun notificationsOutsideARunAreNotRecorded() {
        val service = Robolectric.buildService(ProbeNotificationListener::class.java).create()
        try {
            service.get().onListenerConnected()
            controller.setConsent(ProbeNotificationListener.ACCESS, true)
            controller.select("T5")
            val call = StatusBarNotification("com.whatsapp", "com.whatsapp", 1, null, 10, 0, 0,
                Notification.Builder(app).setCategory(Notification.CATEGORY_CALL).build(), android.os.Process.myUserHandle(), 10)
            assertSilent { service.get().onNotificationPosted(call) }
        } finally { service.destroy() }
    }
}
