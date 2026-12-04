/*
 * *******************************************************************************
 * Copyright (C) QuantActions AG - All Rights Reserved
 * Unauthorized copying of this file, via any medium is strictly prohibited
 * Proprietary and confidential
 * Written by Enea Ceolini <enea.ceolini@quantactions.com>, August 2024
 * *******************************************************************************
 */

package com.quantactions.sdk

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.quantactions.sdk.data.local.MVPDao
import com.quantactions.sdk.data.local.MVPRoomDatabase
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(DelicateCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ActuatorSessionLifecycleTest {

    private lateinit var context: Context
    private lateinit var database: MVPRoomDatabase
    private lateinit var mvpDao: MVPDao
    private lateinit var actuator: Actuator

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        database = Room.inMemoryDatabaseBuilder(
            context,
            MVPRoomDatabase::class.java
        ).allowMainThreadQueries().build()
        mvpDao = database.mvpDao()

        // Reset Actuator singleton and inject in-memory DAO so tests are isolated
        val instanceField = Actuator::class.java.getDeclaredField("INSTANCE")
        instanceField.isAccessible = true
        instanceField.set(null, null)

        actuator = Actuator.getInstance(context)
        val daoField = Actuator::class.java.getDeclaredField("mvpDao")
        daoField.isAccessible = true
        daoField.set(actuator, mvpDao)
    }

    @After
    fun tearDown() {
        database.close()
        val instanceField = Actuator::class.java.getDeclaredField("INSTANCE")
        instanceField.isAccessible = true
        instanceField.set(null, null)
    }

    @Test
    fun alwaysOnMultiSessionPersistsAllTapsAndRetrievesByTimeWindow() = runTest {
        val baseTime = 1_700_000_000_000L

        // Session 1: screen ON -> 3 taps -> screen OFF
        actuator.startSession(baseTime)
        actuator.recordTap(baseTime + 100, context)
        actuator.recordTap(baseTime + 300, context)
        actuator.recordTap(baseTime + 600, context)
        actuator.saveSession(baseTime + 1000, context)

        // Session 2: screen ON -> 2 taps -> screen OFF
        val s2Start = baseTime + 5000
        actuator.startSession(s2Start)
        actuator.recordTap(s2Start + 200, context)
        actuator.recordTap(s2Start + 500, context)
        actuator.saveSession(s2Start + 1000, context)

        val all = mvpDao.getTapsInTimeWindow(baseTime - 500, s2Start + 2000)
        assertEquals(2, all.size)
        assertEquals(5L, all.sumOf { it.tapsSession })
        assertEquals(baseTime, all[0].start)
        assertEquals(s2Start, all[1].start)
    }

    @Test
    fun resumeWhileScreenAlreadyOnStartsCollectingImmediatelyWithoutPriorScreenOn() = runTest {
        val resumeTime = 1_700_000_100_000L

        // Simulate resumeDataCollection when screen is already ON (no ACTION_SCREEN_ON broadcast)
        actuator.ensureSessionStarted(resumeTime)
        actuator.recordTap(resumeTime + 200, context)
        actuator.recordTap(resumeTime + 450, context)
        actuator.recordTap(resumeTime + 700, context)

        // Flush on pauseDataCollection (skipIfEmpty = true) without waiting for screen off
        actuator.saveSession(resumeTime + 1000, context, skipIfEmpty = true)

        val sessions = mvpDao.getTapsInTimeWindow(resumeTime - 100, resumeTime + 1500)
        assertEquals(1, sessions.size)
        assertEquals(3L, sessions[0].tapsSession)
        assertEquals(resumeTime, sessions[0].start)
        assertEquals(resumeTime + 1000, sessions[0].stop)
        assertFalse(actuator.hasPendingTaps())
    }

    @Test
    fun pauseFlushRacingWithScreenOffDoesNotDuplicateOrDropTaps() = runTest {
        val t0 = 1_700_000_200_000L
        actuator.ensureSessionStarted(t0)
        actuator.recordTap(t0 + 100, context)
        actuator.recordTap(t0 + 250, context)

        // First flush (e.g. ACTION_SCREEN_OFF) saves the 2 taps
        actuator.saveSession(t0 + 500, context)
        // Second flush (e.g. pauseDataCollection with skipIfEmpty = true) must be a clean no-op
        actuator.saveSession(t0 + 520, context, skipIfEmpty = true)

        val sessions = mvpDao.getTapsInTimeWindow(t0 - 100, t0 + 1000)
        assertEquals(1, sessions.size)
        assertEquals(2L, sessions[0].tapsSession)
    }

    @Test
    fun delayedScreenOnBroadcastPreservesEarlyWakeUpTaps() = runTest {
        val wakeTime = 1_700_000_300_000L

        // User taps immediately after screen lights up BEFORE delayed ACTION_SCREEN_ON arrives
        actuator.recordTap(wakeTime + 50, context)
        actuator.recordTap(wakeTime + 120, context)

        // Delayed ACTION_SCREEN_ON arrives at wakeTime + 300
        actuator.startSession(wakeTime + 300)
        actuator.recordTap(wakeTime + 500, context)

        // Screen turns off
        actuator.saveSession(wakeTime + 1000, context)

        val sessions = mvpDao.getTapsInTimeWindow(wakeTime - 100, wakeTime + 1500)
        assertEquals(1, sessions.size)
        assertEquals("Early wake-up taps must not be wiped by delayed ACTION_SCREEN_ON", 3L, sessions[0].tapsSession)
        assertTrue("Session start must be <= earliest tap", sessions[0].start <= wakeTime + 50)
    }

    @Test
    fun multiCyclePauseResumeResetsStartTimeBetweenSessions() = runTest {
        val cycle1Start = 1_700_000_400_000L
        actuator.ensureSessionStarted(cycle1Start)
        actuator.recordTap(cycle1Start + 100, context)
        actuator.saveSession(cycle1Start + 500, context, skipIfEmpty = true)

        // Cycle 2 starts 1 hour later while screen is already ON
        val cycle2Start = cycle1Start + 3_600_000L
        actuator.ensureSessionStarted(cycle2Start)
        actuator.recordTap(cycle2Start + 150, context)
        actuator.recordTap(cycle2Start + 300, context)
        actuator.saveSession(cycle2Start + 600, context, skipIfEmpty = true)

        val cycle2Window = mvpDao.getTapsInTimeWindow(cycle2Start - 100, cycle2Start + 1000)
        assertEquals(1, cycle2Window.size)
        assertEquals(2L, cycle2Window[0].tapsSession)
        assertEquals("Cycle 2 must not inherit stale startTime from Cycle 1", cycle2Start, cycle2Window[0].start)
    }
}
