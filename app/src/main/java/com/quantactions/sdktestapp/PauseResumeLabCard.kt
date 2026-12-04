/*
 * *******************************************************************************
 * Copyright (C) QuantActions AG - All Rights Reserved
 * Unauthorized copying of this file, via any medium is strictly prohibited
 * Proprietary and confidential
 * Written by Enea Ceolini <enea.ceolini@quantactions.com>, August 2024
 * *******************************************************************************
 */

package com.quantactions.sdktestapp

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.quantactions.sdk.BasicInfo
import com.quantactions.sdk.QA
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun PauseResumeLabCard(
    qa: QA?,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    var canDraw by remember { mutableStateOf(qa?.canDraw(context) ?: false) }
    var canUsage by remember { mutableStateOf(qa?.canUsage(context) ?: false) }
    var canActivity by remember { mutableStateOf(qa?.canActivity(context) ?: false) }
    var isInitialized by remember { mutableStateOf(false) }
    var isInitializing by remember { mutableStateOf(false) }
    var isRunning by remember { mutableStateOf(qa?.isDataCollectionRunning(context) ?: false) }
    var windowStartMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var localTapCount by remember { mutableIntStateOf(0) }
    var retrievedSummary by remember {
        mutableStateOf(
            if (canDraw && canUsage && canActivity) "Tap Init QA SDK to unlock lab"
            else "Grant Draw, Usage & Activity permissions first"
        )
    }

    val refreshState = {
        canDraw = qa?.canDraw(context) ?: false
        canUsage = qa?.canUsage(context) ?: false
        canActivity = qa?.canActivity(context) ?: false
        isRunning = qa?.isDataCollectionRunning(context) ?: false
    }

    // Re-check permissions when returning from Settings screens.
    DisposableEffect(lifecycleOwner, qa) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refreshState()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val activityPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { refreshState() }

    val allPermissionsGranted = canDraw && canUsage && canActivity

    Card(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 8.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant
        )
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(
                text = "Tap Collection Lab (Pause / Resume)",
                style = MaterialTheme.typography.titleMedium
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "Service: ${if (isRunning) "RUNNING" else "PAUSED"} | Draw=$canDraw Usage=$canUsage Act=$canActivity",
                style = MaterialTheme.typography.bodySmall
            )
            Spacer(modifier = Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                OutlinedButton(
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp),
                    enabled = qa != null && !canDraw,
                    onClick = { qa?.requestOverlayPermission(context) }
                ) {
                    Text(if (canDraw) "Draw ✓" else "Draw")
                }

                OutlinedButton(
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp),
                    enabled = qa != null && !canUsage,
                    onClick = { qa?.requestUsagePermission(context) }
                ) {
                    Text(if (canUsage) "Usage ✓" else "Usage")
                }

                OutlinedButton(
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp),
                    enabled = qa != null && !canActivity,
                    onClick = {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            activityPermissionLauncher.launch(Manifest.permission.ACTIVITY_RECOGNITION)
                        } else {
                            refreshState()
                        }
                    }
                ) {
                    Text(if (canActivity) "Act ✓" else "Activity")
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            Button(
                modifier = Modifier.fillMaxWidth(),
                enabled = qa != null && allPermissionsGranted && !isInitializing && !isInitialized,
                onClick = {
                    isInitializing = true
                    retrievedSummary = "Initializing QA SDK..."
                    scope.launch {
                        val result = withContext(Dispatchers.IO) {
                            runCatching {
                                qa?.init(
                                    context.applicationContext,
                                    BuildConfig.QA_API_KEY,
                                    BasicInfo(1991, QA.Gender.MALE)
                                )
                            }
                        }
                        isInitializing = false
                        result.onSuccess {
                            isInitialized = true
                            isRunning = qa?.isDataCollectionRunning(context) ?: false
                            retrievedSummary = "QA SDK initialized"
                        }.onFailure { e ->
                            retrievedSummary = "Init failed: ${e.message}"
                        }
                    }
                }
            ) {
                Text(
                    when {
                        isInitializing -> "Initializing QA SDK..."
                        isInitialized -> "QA SDK Initialized"
                        else -> "Init QA SDK"
                    }
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    modifier = Modifier.weight(1f),
                    enabled = isInitialized && allPermissionsGranted && !isRunning,
                    onClick = {
                        windowStartMs = System.currentTimeMillis()
                        localTapCount = 0
                        qa?.resumeDataCollection(context)
                        isRunning = qa?.isDataCollectionRunning(context) ?: true
                        retrievedSummary = "Resumed collection; window reset"
                    }
                ) {
                    Text("Resume")
                }

                OutlinedButton(
                    modifier = Modifier.weight(1f),
                    enabled = isInitialized && allPermissionsGranted && isRunning,
                    onClick = {
                        qa?.pauseDataCollection(context)
                        isRunning = qa?.isDataCollectionRunning(context) ?: false
                        retrievedSummary = "Paused & flushed collection"
                    }
                ) {
                    Text("Pause")
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    modifier = Modifier.weight(1f),
                    enabled = isInitialized && allPermissionsGranted,
                    onClick = { localTapCount += 1 }
                ) {
                    Text("Tap Pad ($localTapCount)")
                }

                Button(
                    modifier = Modifier.weight(1f),
                    enabled = isInitialized && allPermissionsGranted,
                    onClick = {
                        val endMs = System.currentTimeMillis() + 1000L
                        scope.launch {
                            retrievedSummary = withContext(Dispatchers.IO) {
                                try {
                                    val res = qa?.getTapsAndAppsInTimeWindow(windowStartMs - 1000L, endMs)
                                    if (res == null) {
                                        "QA SDK unavailable"
                                    } else {
                                        val totalTaps = res.taps.sumOf { it.tapsSession }
                                        "Sessions: ${res.taps.size} | SDK Taps: $totalTaps (Pad: $localTapCount)"
                                    }
                                } catch (e: Exception) {
                                    "Error: ${e.message}"
                                }
                            }
                            isRunning = qa?.isDataCollectionRunning(context) ?: false
                        }
                    }
                ) {
                    Text("Retrieve Taps")
                }
            }

            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = retrievedSummary,
                style = MaterialTheme.typography.bodyMedium
            )
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun PauseResumeLabCardPreview() {
    MaterialTheme {
        PauseResumeLabCard(qa = null)
    }
}
