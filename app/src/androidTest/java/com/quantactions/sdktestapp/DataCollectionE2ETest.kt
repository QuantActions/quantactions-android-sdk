/*
 * *******************************************************************************
 * Copyright (C) QuantActions AG - All Rights Reserved
 * Unauthorized copying of this file, via any medium is strictly prohibited
 * Proprietary and confidential
 * Written by Enea Ceolini <enea.ceolini@quantactions.com>, August 2024
 * *******************************************************************************
 */

package com.quantactions.sdktestapp

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import com.quantactions.sdk.BasicInfo
import com.quantactions.sdk.CapabilitiesManager
import com.quantactions.sdk.ManagePref2
import com.quantactions.sdk.QA
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.lang.reflect.Proxy

/**
 * End-to-End Instrumented Tests for local tap collection in the QuantActions SDK.
 *
 * Uses ONLY real OS broadcasts (UiDevice.sleep() / UiDevice.wakeUp()) and public QA APIs
 * (no synthetic screen_state intents) to prove:
 * 1. Always-On multi-session local tap retrieval after real screen-off events.
 * 2. Pause/Resume with real screen-off before pause.
 * 3. Pause flushing unsaved taps immediately even without a screen-off event.
 * 4. Repeated Pause/Resume cycles with zero dropped taps and no stale startTime leakage.
 */
@RunWith(AndroidJUnit4::class)
class DataCollectionE2ETest {

    private lateinit var device: UiDevice
    private lateinit var context: Context
    private lateinit var qa: QA
    private lateinit var preferences: ManagePref2

    @Before
    fun setUp() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        device = UiDevice.getInstance(instrumentation)
        context = instrumentation.targetContext

        val packageName = context.packageName
        instrumentation.uiAutomation.executeShellCommand("appops set $packageName SYSTEM_ALERT_WINDOW allow")
        instrumentation.uiAutomation.executeShellCommand("appops set $packageName GET_USAGE_STATS allow")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            instrumentation.uiAutomation.executeShellCommand("pm grant $packageName android.permission.ACTIVITY_RECOGNITION")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            instrumentation.uiAutomation.executeShellCommand("pm grant $packageName android.permission.POST_NOTIFICATIONS")
        }

        // Visual touch feedback for device observation
        instrumentation.uiAutomation.executeShellCommand("settings put system show_touches 1")

        wakeAndUnlock()

        try {
            if (com.google.firebase.FirebaseApp.getApps(context).isEmpty()) {
                com.google.firebase.FirebaseApp.initializeApp(context)
            }
        } catch (_: Exception) {}

        // Pre-configure preferences to avoid remote registration network calls during test
        preferences = ManagePref2.getInstance(context)
        preferences.apiKey = "test_api_key"
        preferences.identityId = "test_identity_id"
        preferences.deviceID = "test_device_id"
        preferences.password = "test_password"
        preferences.isDeviceRegistered = true
        preferences.areCredentialsRegistered = true
        preferences.isOauthActivated = true
        preferences.isDataCollectionPaused = false

        qa = QA.getInstance(context)
        runBlocking {
            qa.init(
                context = context,
                apiKey = "test_api_key",
                basicInfo = BasicInfo(1990, QA.Gender.MALE, true)
            )
        }
        // Inject simulated "raw" capability on the active QAPrivate -> NetworkManager -> CapabilitiesManager
        injectRawCapability(qa)
        assertTrue("Expected raw capability to be active for test", qa.hasFeature("raw"))
        SystemClock.sleep(1000)
    }

    @After
    fun tearDown() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.uiAutomation.executeShellCommand("settings put system show_touches 0")
        try {
            qa.resumeDataCollection(context)
            wakeAndUnlock()
        } catch (_: Exception) {}
    }

    private fun wakeAndUnlock() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        device.wakeUp()
        instrumentation.uiAutomation.executeShellCommand("wm dismiss-keyguard")
        SystemClock.sleep(800)
    }

    private fun launchMainActivity() {
        val launchIntent = context.packageManager.getLaunchIntentForPackage(context.packageName)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        }
        if (launchIntent != null) {
            context.startActivity(launchIntent)
            device.wait(Until.hasObject(By.pkg(context.packageName).depth(0)), 5000)
        }
        SystemClock.sleep(800)
    }

    private fun performTaps(count: Int, spacingMs: Long = 350L) {
        val centerX = device.displayWidth / 2
        val centerY = (device.displayHeight * 0.72f).toInt() // Safe region below top controls
        for (i in 0 until count) {
            val x = centerX + ((i % 3) - 1) * 80
            val y = centerY + ((i / 3) - 1) * 50
            device.click(x, y)
            SystemClock.sleep(spacingMs)
        }
    }

    private fun pollTaps(startMs: Long, stopMs: Long, minExpected: Int, timeoutMs: Long = 6000L): QA.TapsAndApps? {
        val deadline = System.currentTimeMillis() + timeoutMs
        var latest: QA.TapsAndApps? = null
        while (System.currentTimeMillis() < deadline) {
            val res = qa.getTapsAndAppsInTimeWindow(startMs, stopMs)
            latest = res
            if (res.taps.sumOf { it.tapsSession } >= minExpected) {
                return res
            }
            SystemClock.sleep(250)
        }
        return latest
    }

    /**
     * Proof 1 (Always-On): Verifies that continuous data collection captures taps across
     * multiple real OS screen-on / screen-off cycles without any synthetic broadcast intents.
     */
    @Test
    fun testAlwaysOnMultiSessionLocalTapRetrieval() {
        wakeAndUnlock()
        launchMainActivity()

        val windowStart = System.currentTimeMillis()

        // Session 1: real taps -> real physical screen-off
        performTaps(4)
        device.sleep()
        SystemClock.sleep(1500)

        // Session 2: real physical screen-on -> real taps -> real physical screen-off
        wakeAndUnlock()
        performTaps(4)
        device.sleep()
        SystemClock.sleep(1500)

        wakeAndUnlock()
        val windowStop = System.currentTimeMillis() + 1000

        val result = pollTaps(windowStart - 1000, windowStop, minExpected = 8)
        assertNotNull("TapsAndApps result should not be null", result)
        val totalTaps = result!!.taps.sumOf { it.tapsSession }
        assertTrue(
            "Expected at least 2 sessions in Always-On mode, got ${result.taps.size} (taps=$totalTaps)",
            result.taps.size >= 2
        )
        assertTrue(
            "Expected at least 8 taps across 2 sessions in Always-On mode, got $totalTaps",
            totalTaps >= 8
        )
    }

    /**
     * Proof 2 (Pause/Resume + Screen-Off): Verifies client workflow where collection is paused,
     * resumed while screen is already ON, taps are performed, real screen-off occurs, then paused
     * and queried.
     */
    @Test
    fun testPauseResumeWithScreenOffBeforePause() {
        wakeAndUnlock()
        launchMainActivity()

        // Start from a paused state
        qa.pauseDataCollection(context)
        SystemClock.sleep(800)
        assertFalse("Service should be stopped after pauseDataCollection", qa.isDataCollectionRunning(context))

        // Resume while screen is ALREADY ON (no ACTION_SCREEN_ON broadcast)
        val windowStart = System.currentTimeMillis()
        qa.resumeDataCollection(context)
        SystemClock.sleep(800)

        performTaps(5)

        // Real physical screen-off triggers ACTION_SCREEN_OFF -> saveSession
        device.sleep()
        SystemClock.sleep(1500)

        wakeAndUnlock()
        qa.pauseDataCollection(context)
        val windowStop = System.currentTimeMillis() + 1000

        val result = pollTaps(windowStart - 1000, windowStop, minExpected = 5)
        assertNotNull(result)
        val totalTaps = result!!.taps.sumOf { it.tapsSession }
        assertTrue(
            "Expected at least 5 taps after resume -> tap -> screen-off -> pause, got $totalTaps",
            totalTaps >= 5
        )
    }

    /**
     * Proof 3 (Pause Flushes Without Screen-Off): Verifies that calling pauseDataCollection
     * while the screen is still ON flushes collected taps immediately so an immediate
     * getTapsAndAppsInTimeWindow call on the very next line observes all taps.
     */
    @Test
    fun testPauseFlushesUnsavedTapsImmediatelyWithoutScreenOff() {
        wakeAndUnlock()
        launchMainActivity()

        qa.pauseDataCollection(context)
        SystemClock.sleep(800)

        val windowStart = System.currentTimeMillis()
        qa.resumeDataCollection(context)
        SystemClock.sleep(800)

        performTaps(5)

        // Pause WITHOUT turning screen off, then immediately query with zero polling
        qa.pauseDataCollection(context)
        val windowStop = System.currentTimeMillis() + 1000

        val immediateResult = qa.getTapsAndAppsInTimeWindow(windowStart - 1000, windowStop)
        val totalTaps = immediateResult.taps.sumOf { it.tapsSession }
        assertTrue(
            "Expected >= 5 taps flushed immediately on pauseDataCollection without screen-off, got $totalTaps",
            totalTaps >= 5
        )
    }

    /**
     * Proof 4 (Repeated Pause/Resume Stress): Runs 3 consecutive resume -> tap -> pause -> query
     * cycles back-to-back, asserting zero dropped taps and clean startTime isolation per cycle.
     */
    @Test
    fun testRepeatedPauseResumeCyclesDropZeroTaps() {
        wakeAndUnlock()
        launchMainActivity()

        qa.pauseDataCollection(context)
        SystemClock.sleep(600)

        for (cycle in 1..3) {
            val cycleStart = System.currentTimeMillis()
            qa.resumeDataCollection(context)
            SystemClock.sleep(600)

            performTaps(3, spacingMs = 300L)

            qa.pauseDataCollection(context)
            val cycleStop = System.currentTimeMillis() + 500

            val res = qa.getTapsAndAppsInTimeWindow(cycleStart - 500, cycleStop)
            val taps = res.taps.sumOf { it.tapsSession }
            assertTrue(
                "Cycle $cycle: expected >= 3 taps immediately after pause, got $taps (sessions=${res.taps.size})",
                taps >= 3
            )
            SystemClock.sleep(500)
        }
    }

    /**
     * Injects "raw" feature capability into CapabilitiesManager using dynamic reflection proxy,
     * enabling getTapsAndAppsInTimeWindow to execute without requiring live RSA token verification.
     */
    private fun injectRawCapability(qaInstance: QA) {
        val decodedJwtClass = Class.forName("com.auth0.jwt.interfaces.DecodedJWT")
        val claimClass = Class.forName("com.auth0.jwt.interfaces.Claim")

        val claimProxy = Proxy.newProxyInstance(
            claimClass.classLoader,
            arrayOf(claimClass)
        ) { _, method, _ ->
            if (method.name == "asList") {
                listOf("raw", "export")
            } else null
        }

        val jwtProxy = Proxy.newProxyInstance(
            decodedJwtClass.classLoader,
            arrayOf(decodedJwtClass)
        ) { _, method, args ->
            if (method.name == "getClaim" && args?.getOrNull(0) == "features") {
                claimProxy
            } else null
        }

        val qaPrivateField = QA::class.java.getDeclaredField("qaPrivate").apply { isAccessible = true }
        val qaPrivate = qaPrivateField.get(qaInstance)!!

        val networkManagerField = qaPrivate.javaClass.getDeclaredField("networkManager").apply { isAccessible = true }
        val networkManager = networkManagerField.get(qaPrivate)!!

        val capManagerField = networkManager.javaClass.getDeclaredField("capabilitiesManager").apply { isAccessible = true }
        val capabilitiesManager = capManagerField.get(networkManager)!!

        val jwtField = CapabilitiesManager::class.java.getDeclaredField("currentDecodedJWT").apply { isAccessible = true }
        jwtField.set(capabilitiesManager, jwtProxy)
    }
}
