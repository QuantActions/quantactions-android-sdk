/*
 * *******************************************************************************
 * Copyright (C) QuantActions AG - All Rights Reserved
 * Unauthorized copying of this file, via any medium is strictly prohibited
 * Proprietary and confidential
 * Written by Enea Ceolini <enea.ceolini@quantactions.com>, August 2024
 * *******************************************************************************
 */

package com.quantactions.sdktestapp

import android.os.Bundle
import android.os.StrictMode
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import com.quantactions.sdktestapp.charts.Chart
import com.quantactions.sdktestapp.utils.Components
import dagger.hilt.android.AndroidEntryPoint


/**
 * Main Activity of the App that is launched when one opens the app.
 * */
@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    private val metricsViewModel: MetricsViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(
                android.graphics.Color.WHITE,
                android.graphics.Color.WHITE
            ),
            navigationBarStyle = SystemBarStyle.light(
                android.graphics.Color.WHITE,
                android.graphics.Color.WHITE
            )
        )
        super.onCreate(savedInstanceState)

        if (BuildConfig.DEBUG) prepareDebugEnvironment()

        setContent {

            val sleepScoreState by metricsViewModel.mapOfScoresStateFlows[Score.SLEEP_SCORE]!!.collectAsState()
            val cognitiveFitnessState by metricsViewModel.mapOfScoresStateFlows[Score.COGNITIVE_FITNESS]!!.collectAsState()
            val cognitiveFitnessTrendState by metricsViewModel.mapOfScoresStateFlows[ScoreTrend.COGNITIVE_FITNESS]!!.collectAsState()
            val socialEngagementScoreState by metricsViewModel.mapOfScoresStateFlows[Score.SOCIAL_ENGAGEMENT]!!.collectAsState()
            val actionSpeed by metricsViewModel.mapOfScoresStateFlows[Score.ACTION_SPEED]!!.collectAsState()
            val sleepSummaryState by metricsViewModel.mapOfScoresStateFlows[Score.SLEEP_SUMMARY]!!.collectAsState()
            val screenTimeState by metricsViewModel.mapOfScoresStateFlows[Score.SCREEN_TIME_AGGREGATE]!!.collectAsState()

            var selectedChart by remember { mutableStateOf(Chart.WEEK) }

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.White)
                    .safeDrawingPadding(),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {

                PoweredByQuantActions()

                PauseResumeLabCard(qa = com.quantactions.sdk.QA.getInstance(this@MainActivity))

                ChartRadioButton(selectedChart = selectedChart) {
                    selectedChart = it
                }

                PVTButton {
                    metricsViewModel.startPVT()
                }

                Components(
                    cognitiveFitness = cognitiveFitnessState,
                    cognitiveFitnessTrend = cognitiveFitnessTrendState,
                    sleepQuality = sleepScoreState,
                    sleepSummary = sleepSummaryState,
                    socialEngagement = socialEngagementScoreState,
                    screenTimeAggregate = screenTimeState,
                    actionSpeed = actionSpeed,
                    currentChart = selectedChart,
                    basicInfo = metricsViewModel.getBasicInfo()
                )
            }
        }
    }

    private fun prepareDebugEnvironment(strictMode: Boolean = false) {
        if (strictMode) {
            try {
                Class.forName("dalvik.system.CloseGuard")
                    .getMethod("setEnabled", Boolean::class.javaPrimitiveType)
                    .invoke(null, true)
            } catch (e: ReflectiveOperationException) {
                throw RuntimeException(e)
            }
            StrictMode.setVmPolicy(
                StrictMode.VmPolicy.Builder()
                    .detectLeakedClosableObjects()
                    .penaltyLog()
                    .build()
            )
            StrictMode.enableDefaults()
        }
    }

}
