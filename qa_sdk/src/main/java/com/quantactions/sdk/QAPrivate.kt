/*
 * *******************************************************************************
 * Copyright (C) QuantActions AG - All Rights Reserved
 * Unauthorized copying of this file, via any medium is strictly prohibited
 * Proprietary and confidential
 * Written by Enea Ceolini <enea.ceolini@quantactions.com>, August 2024
 * *******************************************************************************
 */
@file:Suppress("HardCodedStringLiteral")

package com.quantactions.sdk

import android.Manifest
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.Cursor
import android.os.Build
import android.os.PowerManager
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import com.google.firebase.Firebase
import com.google.firebase.crashlytics.crashlytics
import com.google.firebase.crashlytics.setCustomKeys
import com.google.firebase.messaging.FirebaseMessaging
import com.hadiyarajesh.flower_core.ApiEmptyResponse
import com.hadiyarajesh.flower_core.ApiErrorResponse
import com.hadiyarajesh.flower_core.ApiSuccessResponse
import com.quantactions.sdk.cognitivetests.CognitiveTest
import com.quantactions.sdk.cognitivetests.CognitiveTestResult
import com.quantactions.sdk.data.api.NetworkManager
import com.quantactions.sdk.data.api.adapters.SubscriptionWithQuestionnaires
import com.quantactions.sdk.data.entity.CodeOfApp
import com.quantactions.sdk.data.entity.Cohort
import com.quantactions.sdk.data.entity.DeviceHealthParsed
import com.quantactions.sdk.data.entity.HourlyTapsEntity
import com.quantactions.sdk.data.entity.JournalEventEntity
import com.quantactions.sdk.data.entity.QuestionnaireResponseEntity
import com.quantactions.sdk.data.entity.QuestionnaireWithCohortName
import com.quantactions.sdk.data.entity.TimestampedEntity
import com.quantactions.sdk.data.local.MVPRoomDatabase.Companion.getDatabase
import com.quantactions.sdk.data.model.JournalEntry
import com.quantactions.sdk.data.repository.CognitiveTestRepository
import com.quantactions.sdk.data.repository.DeviceRepository
import com.quantactions.sdk.data.repository.IdentityRepository
import com.quantactions.sdk.data.repository.JournalRepository
import com.quantactions.sdk.data.repository.MetricRepository
import com.quantactions.sdk.data.repository.MockRepository
import com.quantactions.sdk.data.repository.StudyRepository
import com.quantactions.sdk.data.stringify
import com.quantactions.sdk.exceptions.QASDKException
import com.quantactions.sdk.exceptions.SDKNotInitialisedException
import com.quantactions.sdk.workers.RegisterWorker
import com.quantactions.sdk.workers.UpdateDeviceWorker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import timber.log.Timber
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Calendar
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Created by enea on 12/11/16.
 * Contact: enea.ceolini@quantactions.com
 */
internal class QAPrivate private constructor(
    private val identityRepository: IdentityRepository,
    private val studyRepository: StudyRepository,
    private val journalRepository: JournalRepository,
    private val deviceRepository: DeviceRepository,
    private val cognitiveTestRepository: CognitiveTestRepository,
    private val metricRepository: MetricRepository,
    private val networkManager: NetworkManager,
    private val preferences: ManagePref2,
    private var firebaseToken: String? = null
) {

    internal val identityRepo = identityRepository
    internal val studyRepo = studyRepository
    internal val journalRepo = journalRepository
    internal val deviceRepo = deviceRepository
    internal val cognitiveRepo = cognitiveTestRepository
    internal val metricRepo = metricRepository

    companion object {
        @Volatile
        private var INSTANCE: QAPrivate? = null

        fun getInstance(context: Context): QAPrivate {
            synchronized(this) {
                var instance = INSTANCE
                if (instance == null) {
                    val preferences = ManagePref2.getInstance(context)
                    val networkManager = NetworkManager.getInstance(context, preferences)
                    val identityRepo = IdentityRepository(preferences, networkManager)
                    val journalRepo = JournalRepository(identityRepo, networkManager, getDatabase(context).mvpDao())
                    val studyRepo = StudyRepository(preferences, identityRepo, networkManager, getDatabase(context).mvpDao(), WorkManager.getInstance(context))
                    val cognitiveRepo = CognitiveTestRepository(identityRepo, networkManager, getDatabase(context).cognitiveTestDao())
                    val deviceRepo = DeviceRepository(context, preferences, identityRepo, networkManager, getDatabase(context).mvpDao())
                    val metricRepo = MetricRepository(identityRepo, networkManager, getDatabase(context).mvpDao())
                    
                    instance = QAPrivate(
                        identityRepo, studyRepo, journalRepo, deviceRepo, cognitiveRepo, metricRepo,
                        networkManager, preferences,
                    )
                    INSTANCE = instance
                }
                return instance
            }
        }
    }

    var activityPermissionNotification: ActivityPermissionNotification = ActivityPermissionNotificationImpl()
    var restartedRequiredNotification: RestartedRequiredNotification = RestartedRequiredNotificationImpl()
    val deviceID: String
        get() = identityRepository.deviceID
    val identityId: String
        get() = identityRepository.identityId
    val password: String
        get() = identityRepository.password
    val basicInfo: BasicInfo
        get() = identityRepository.getBasicInfo()

    fun getQuestionnaireResponses() = studyRepository.getQuestionnaireResponses()
    fun getPendingCognitiveTests() = cognitiveTestRepository.getPendingCognitiveTests()
    fun getPendingJournalEntries() = journalRepository.getPendingJournalEntries()
    fun getPendingJournalEntriesToDelete() = journalRepository.getPendingJournalEntriesToDelete()
    fun getTapDataParsedToSync() = deviceRepository.getTapDataParsedToSync()
    fun getDeviceHealthParsedToSync() = deviceRepository.getDeviceHealthParsedToSync()
    fun getActivityToSync() = deviceRepository.getActivityToSync()
    internal val mvpDao = deviceRepository.mvpDao

    suspend fun checkRegisteredStatus(): Boolean = identityRepository.checkRegisteredStatus()

    fun isDeviceRegistered(): Boolean {
        return identityRepository.deviceID != ""
    }

    private fun registerDeviceAsync(context: Context) {
        val registerWork = OneTimeWorkRequest.Builder(RegisterWorker::class.java)
            .addTag("registerUser")
            .build()
        val updateDeviceWork = OneTimeWorkRequest.Builder(UpdateDeviceWorker::class.java)
            .addTag("updateDevice")
            .build()
        WorkManager.getInstance(context).beginUniqueWork(
            "registerUser",
            ExistingWorkPolicy.KEEP,
            registerWork
        ).then(updateDeviceWork).enqueue()
    }

    @Throws(QASDKException::class)
    suspend fun init(
        context: Context,
        authCode: String,
        basicInfo: BasicInfo = BasicInfo(),
        identityId: String? = null,
        password: String? = null
    ): Boolean {

        preferences.apiKey = authCode
        networkManager.initServices(authCode)

        // Fetch capabilities on init so feature checks (e.g. "raw") don't wait for a 401 token refresh.
        try {
            networkManager.capabilitiesManager.fetchAndStoreCapabilities(networkManager.tokenApi)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.w(e, "Could not fetch capabilities during init")
        }

        if (preferences.identityId == "") {
            preferences.identityId = identityId ?: UUID.randomUUID().toString()
            preferences.password = password ?: GeneratePassword.randomString()
            // if iamIdentity is not null, the identity already exists so we should just login
            if (identityId != null){
                try {
                    val existingIdentity = identityRepository.getIdentity("qa init")
                    preferences.areCredentialsRegistered = true
                    preferences.isOauthActivated = true
                    preferences.selfDeclaredHealthy = existingIdentity.selfDeclaredHealthy == true
                    preferences.gender = QA.Gender.fromString(existingIdentity.gender) ?: QA.Gender.UNKNOWN
                    preferences.yearOfBirth = existingIdentity.yearOfBirth ?: 0
                } catch (e: Exception){
                    preferences.identityId = ""
                    preferences.password = ""
                    throw QASDKException("Identity not found, please register first")
                }

            } else {
                preferences.selfDeclaredHealthy = basicInfo.selfDeclaredHealthy
                preferences.gender = basicInfo.gender
                preferences.yearOfBirth = basicInfo.yearOfBirth
            }

            preferences.oldToNewDBMigrationDone = true
            preferences.oldToNewAPIMigrationDone = true
            // I only register the user is it is the first launch, if this fails it will be retried upon sync
            registerSpecificationsAndDevice(context)
            if (identityId != null) {
                fetchParticipationsSafely()
            }
            checkAndRunService(context)
            settingUpSomeWorkers(context)
            return true

        } else {

            // as we transition away from the old DB this should happen only 1 time
            if (preferences.apiKey == "") {
                Timber.e("apiKey was never set, setting it now to $authCode")
                preferences.apiKey = authCode
            }

            // not first time, I check for running
            checkAndRunService(context)
            settingUpSomeWorkers(context)
            if (isDeviceRegistered() || preferences.isOauthActivated) {
                fetchParticipationsSafely()
            }
            return false
        }
    }

    private suspend fun fetchParticipationsSafely() {
        try {
            studyRepository.getSubscriptions()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.w("Could not fetch participations during init: ${e.message}")
        }
    }

    private fun checkAndRunService(context: Context) {
        if (preferences.canDraw(context)) {
            makeServiceForeground(context)
            Timber.d("Service NOT running, launching")
        } else {
            Timber.d("Overlay not granted, try to launch anyway")
            makeServiceForeground(context)
        }
    }

    internal fun settingUpSomeWorkers(context: Context) {
        val alarm = QABroadcastReceiver()
        alarm.setAlarm(context)

        // instantiate the worker
        val constraints = Constraints.Builder()
            .build()

        // Runs every hour
        val syncRequest = PeriodicWorkRequest.Builder(SyncWorker::class.java, 1, TimeUnit.HOURS)
            .setConstraints(constraints)
            .setInitialDelay(2, TimeUnit.MINUTES)
            .addTag(context.packageName + ":com.quantactions.sdk.SyncWorker")
            .build()
        val relaunchRequest =
            PeriodicWorkRequest.Builder(RelaunchWorker::class.java, 15, TimeUnit.MINUTES)
                .setConstraints(constraints)
                .setInitialDelay(2, TimeUnit.MINUTES)
                .addTag(context.packageName + ":com.quantactions.sdk.RelaunchWorker")
                .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            context.packageName + ":com.quantactions.sdk.SyncWorker",
            ExistingPeriodicWorkPolicy.KEEP,
            syncRequest
        )
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            context.packageName + ":com.quantactions.sdk.RelaunchWorker",
            ExistingPeriodicWorkPolicy.KEEP,
            relaunchRequest
        )
    }

    @Throws(QASDKException::class)
    private suspend fun registerSpecificationsAndDevice(context: Context) {

        identityRepository.checkRegisteredStatus()

        when (val response = deviceRepository.registerDeviceSpecifications()) {
            is ApiEmptyResponse -> {
                throw QASDKException("Device registration failed, this should, never happen")
            }

            is ApiErrorResponse -> {
                Timber.e("Register spec and device error ${response.errorMessage}")
                registerDeviceAsync(context)
                throw QASDKException("Device registration failed, retrying later")
            }

            is ApiSuccessResponse -> {
                if (response.body != null) {
                    Timber.d("Registered device specs -> ${response.body!!.id}")
                    deviceRepository.saveDeviceSpecificationsId(response.body!!.id)
                    registerDevice(context, response.body!!.id)
                } else {
                    throw QASDKException("Device registration failed, this should, never happen")                }
            }
        }

        // I could not do this before cause I needed a login, could be called also somewhere else
        journalRepository.cacheJournalEvents()
    }

    @Throws(QASDKException::class)
    private suspend fun registerDevice(context: Context, id: String) {
        when (val response2 = deviceRepository.registerUser(id)) {
            is ApiEmptyResponse -> {
                throw QASDKException("Device registration failed, this should, never happen")
            }

            is ApiErrorResponse -> {
                Timber.e(response2.errorMessage)
                throw QASDKException("Device registration failed, this should, never happen")
            }

            is ApiSuccessResponse -> {
                preferences.isDeviceRegistered = true
                response2.body?.let {
                    Timber.d("Registered device -> ${it.id}")
                    deviceRepository.setDeviceId(it.id)
                }
            }
        }
    }

    suspend fun linkIdentities(idToLink: String): Boolean {
        return when (identityRepository.linkIdentities(idToLink)) {
            is ApiSuccessResponse, is ApiEmptyResponse -> {
                true
            }
            is ApiErrorResponse -> {
                false
            }
        }
    }

    fun hasFeature(feature: String): Boolean {
        return networkManager.capabilitiesManager.hasFeature(feature)
    }

    fun getFirebaseToken(): String? {
        try {
            FirebaseMessaging.getInstance().token.addOnCompleteListener { task ->
                if (!task.isSuccessful) {
                    Timber.w("Fetching FCM registration token failed ${task.exception}")
                    preferences.getFBCode()
                } else {
                    // Get new FCM registration token
                    firebaseToken = task.result
                    preferences.setFBCode(task.result)
                    Timber.d("TOKEN is :: $firebaseToken")
                }
            }
        } catch (e: Exception) {
            Timber.w("Your app does not integrate Firebase, cannot send crash!")
        }
        return firebaseToken
    }

    @Throws(QASDKException::class)
    suspend fun leaveStudy(participationId: String, studyId: String) {
        return studyRepository.withdraw(participationId, studyId)
    }

    @Throws(QASDKException::class)
    suspend fun reSubscribe(participationId: String) {
        return studyRepository.reSubscribe(participationId)
    }

    @Throws(QASDKException::class)
    suspend fun signUpForStudy(
        studyId: String? = null,
        subscriptionId: String? = null
    ): SubscriptionWithQuestionnaires {
        if (studyId == null && subscriptionId == null) {
            throw QASDKException("You need to provide either a studyId or a subscriptionId")
        }
        return if (subscriptionId != null){
            studyRepository.registerToStudyWithParticipationId(subscriptionId)
        } else {
            studyRepository.registerToStudy(studyId!!)
        }
    }

    suspend fun syncData(context: Context): Boolean {
        return SyncHelper(context).syncAll()
    }

    suspend fun submitNote(text: String) {
        deviceRepository.submitNote(text)
    }

    fun canWithdraw(studyId: String): Boolean {
        val study = studyRepository.getStudiesSingle().find { it.cohortId == studyId }
        return study != null && study.canWithdraw == 1
    }

    fun getLastTaps(flag: QA.Flag): QATaps {
        val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
        return when (flag) {
            QA.Flag.DAY -> {
                // To cover the last 24 hours across date boundaries, look back at least 2 days
                val calRollback = Calendar.getInstance().apply { add(Calendar.DAY_OF_MONTH, -2) }
                val rollBackDate = sdf.format(calRollback.time)
                val latestTaps = deviceRepository.getLatestTaps(rollBackDate)

                // Index by composite key: "yyyy-MM-dd_hour" so different days never overwrite each other
                val tapsMap = latestTaps.associateBy { "${it.date}_${it.hour}" }

                val resultTaps = ArrayList<Int>(flag.timePoints)
                val resultSpeed = ArrayList<Float>(flag.timePoints)

                // Build exactly 24 hourly buckets:
                // i = 0: current hour (Now)
                // i = 1: 1 hour ago
                // ...
                // i = 23: 23 hours ago
                for (i in 0 until flag.timePoints) {
                    val pointCal = Calendar.getInstance().apply { add(Calendar.HOUR_OF_DAY, -i) }
                    val dateStr = sdf.format(pointCal.time)
                    val hourInt = pointCal.get(Calendar.HOUR_OF_DAY)
                    val entry = tapsMap["${dateStr}_$hourInt"]
                    resultTaps.add(entry?.taps ?: 0)
                    val entrySpeed = entry?.speed ?: 0f
                    resultSpeed.add(if (entrySpeed.isFinite() && entrySpeed > 0f) entrySpeed else 0f)
                }

                QATaps(resultTaps, resultTaps.sum(), resultSpeed)
            }

            QA.Flag.WEEK, QA.Flag.MONTH -> {
                val calRollback = Calendar.getInstance().apply { add(Calendar.DAY_OF_MONTH, -flag.timePoints - 1) }
                val rollBackDate = sdf.format(calRollback.time)
                val latestTaps = deviceRepository.getLatestTaps(rollBackDate)

                val tapsByDate = latestTaps.groupBy { it.date }.mapValues { (_, v) -> v.sumOf { it.taps } }
                val speedByDate = latestTaps.groupBy { it.date }.mapValues { (_, v) ->
                    v.filter { it.speed.isFinite() && it.speed > 0f }.maxOfOrNull { it.speed } ?: 0f
                }

                val resultTaps = ArrayList<Int>(flag.timePoints)
                val resultSpeed = ArrayList<Float>(flag.timePoints)

                // Build exactly timePoints daily buckets:
                // i = 0: Today
                // i = 1: Yesterday
                // ...
                // i = flag.timePoints - 1: (timePoints - 1) days ago
                for (i in 0 until flag.timePoints) {
                    val pointCal = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -i) }
                    val dateStr = sdf.format(pointCal.time)
                    resultTaps.add(tapsByDate[dateStr] ?: 0)
                    resultSpeed.add(speedByDate[dateStr] ?: 0f)
                }

                QATaps(resultTaps, resultTaps.sum(), resultSpeed)
            }
        }
    }

    /**
     * Get taps in a precise time window
     * @param startTimestamp start of the time window in milliseconds since epoch
     * @param stopTimestamp end of the time window in milliseconds since epoch
     * @return object containing the list of taps and the list of apps
     * @throws SDKNotInitialisedException if the SDK is not initialised
     * @throws QASDKException if there is an error retrieving the data
     */
    fun getTapsAndAppsInTimeWindow(
        startTimestamp: Long,
        stopTimestamp: Long,
    ): QA.TapsAndApps {

        if (!hasFeature("raw")){
            throw QASDKException("You do not have access to `raw` feature. Get in contact with QuantActions to enable it for your project.")
        }

        // Wait for any in-flight screen-off / pause session persistence to finish committing to Room
        Actuator.getInstanceOrNull()?.awaitPendingSave()

        // Retrieve taps in the time window
        val taps = deviceRepository.getTapsInTimeWindow(startTimestamp, stopTimestamp)

        // Extract all unique app IDs from the retrieved taps
        val ids = mutableSetOf<Int>()
        taps.forEach { session ->
            session.appIds0.literalToIntList().map { ids.add(it) }
        }

        Timber.d("Retrieved ${taps.size} tap sessions with app IDs: $ids")

        // Retrieve app codes for the extracted IDs
        val apps = deviceRepository.getAppCodesByIds(ids.toList())

        return QA.TapsAndApps(taps, apps)
    }

    fun getStudyList(): List<Cohort> {
        return studyRepository.getStudies()
    }

    @Throws(QASDKException::class)
    suspend fun recordQuestionnaireResponse(
        name: String,
        code: String,
        date: Long,
        fullID: String,
        response: Map<String, Any>
    ) {
        val resp = QuestionnaireResponseEntity(
                0,
        fullID,
        name,
        code,
        date,
        JSONObject(response as Map<*, *>).toString()
        )
        return studyRepository.sendQuestionnaireResponse(resp)
    }

    suspend fun getQuestionnairesList(refresh: Boolean = false): List<QuestionnaireWithCohortName> {
        return studyRepository.getQuestionnaires(refresh)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Throws(SDKNotInitialisedException::class)
    fun <P : TimestampedEntity, T> getStat(
        metricOrTrend: CanReturnCompiledTimeSeries<P, T>,
        from: Long = Instant.now().minus(60, ChronoUnit.DAYS).toEpochMilli(),
        to: Long = Instant.now().toEpochMilli(),
        refresh: Boolean = false
    ): Flow<TimeSeries<T>> {
        val participationId = preferences.participationId
        if (participationId.isEmpty()) {
            Timber.w("No participationId found; user is not registered in any study. Returning local/cached stats without network call.")
        }
        return metricRepository.getStat(metricOrTrend, participationId, from, to, refresh = refresh)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun <P : TimestampedEntity, T> getStatSample(
        context: Context,
        apiKey: String,
        score: Metric<P, T>,
        from: Long = Instant.now().minus(60, ChronoUnit.DAYS).toEpochMilli(),
        to: Long = Instant.now().toEpochMilli(),
    ): Flow<TimeSeries<T>> {
        val mockRepository = MockRepository.getInstance(
            context,
            apiKey
        )

        return mockRepository.getStat(
            score,
            from,
            to,
            refresh = true
        )
    }


    @Throws(QASDKException::class)
    suspend fun saveJournalEntry(
        journalEntry: JournalEntry
    ): JournalEntry {
        return journalRepository.saveJournalEntry(journalEntry)
    }


    fun getJournal(): Flow<List<JournalEntry>> {
        return journalRepository.getJournalFromDAO()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun getJournalSample(
        context: Context,
        apiKey: String
    ): List<JournalEntry> {
        val mockRepository = MockRepository.getInstance(
            context,
            apiKey
        )
        mockRepository.cacheJournalEvents()
        return mockRepository.cacheJournal()
    }

    @Throws(SDKNotInitialisedException::class)
    suspend fun journalEventKinds(): List<JournalEventEntity> {
        return journalRepository.journalEventKinds()
    }

    @Throws(QASDKException::class)
    suspend fun deleteJournalEntry(id: String) {
        journalRepository.deleteJournalEntry(id)
    }

    fun getJournalEntry(
        journalEntryId: String
    ): JournalEntry? {
        return journalRepository.getAndResolveJournalEntry(journalEntryId)
    }

    suspend fun subscription(studyId: String? = null): List<Subscription> {
        return if (isDeviceRegistered() || preferences.isOauthActivated) {
            studyRepository.getSubscriptions(studyId)
        } else {
            emptyList()
        }
    }

    @OptIn(DelicateCoroutinesApi::class)
    fun stopReadingService(context: Context) {
        val appContext = context.applicationContext
        preferences.isDataCollectionPaused = true
        // Stop collecting new taps immediately and flush any taps captured since the last screen-on
        // so an immediate getTapsAndAppsInTimeWindow() call after pauseDataCollection observes them.
        Actuator.getInstanceOrNull()?.let { actuator ->
            actuator.removeView(appContext)
            if (actuator.hasPendingTaps()) {
                runBlocking(Dispatchers.IO) {
                    actuator.saveSession(System.currentTimeMillis(), appContext, skipIfEmpty = true)
                }
            } else {
                actuator.awaitPendingSave()
            }
        }
        ReadingsService.isServiceRunning = false
        appContext.stopService(Intent(appContext, ReadingsService::class.java))
    }

    fun isDataCollectionRunning(context: Context): Boolean {
        return QABroadcastReceiver.isMyServiceRunning(ReadingsService::class.java, context)
    }

    fun resumeCollectionRunning(context: Context) {
        val appContext = context.applicationContext
        preferences.isDataCollectionPaused = false
        // Start collecting immediately if the screen is already ON instead of waiting for the next
        // screen-off/screen-on cycle.
        val actuator = Actuator.getInstance(appContext)
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (pm?.isInteractive != false) {
            actuator.ensureSessionStarted(System.currentTimeMillis())
        }
        makeServiceForeground(appContext)
    }

    fun canActivity(context: Context): Boolean {
        return preferences.canActivity(context)
    }

    fun canDraw(context: Context): Boolean {
        return preferences.canDraw(context)
    }

    fun canUsage(context: Context): Boolean {
        return preferences.canUsage(context)
    }

    private val healthIoScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    internal fun logHealthEvent(context: Context, event: String, timestampMs: Long = Instant.now().toEpochMilli()) {
        val batteryLevel = QABroadcastReceiver.getBatteryPercentage(context)
        healthIoScope.launch {
            try {
                mvpDao.insertOrUpdateDeviceHealthParsed(
                    DeviceHealthParsed(
                        0,
                        "$timestampMs",
                        "$batteryLevel",
                        event,
                        timestampMs,
                        timestampMs,
                        0
                    )
                )
            } catch (e: Exception) {
                Timber.w("Failed to log health event $event: ${e.message}")
            }
        }
    }

    /**
     * Queries Android's ApplicationExitInfo (API 30+) to inspect why the previous process/service
     * instance was stopped by the system (e.g., LOW_MEMORY, EXCESSIVE_RESOURCE_USAGE, USER_REQUESTED,
     * FREEZER) and records new exit events into DeviceHealthParsed for backend visibility.
     */
    internal fun recordHistoricalExitReasons(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return
            val exitList = am.getHistoricalProcessExitReasons(context.packageName, 0, 5)
            if (exitList.isEmpty()) return

            val lastRecorded = preferences.lastRecordedExitTimestamp
            var maxTimestamp = lastRecorded

            for (exitInfo in exitList) {
                val exitTs = exitInfo.timestamp
                if (exitTs > lastRecorded) {
                    if (exitTs > maxTimestamp) {
                        maxTimestamp = exitTs
                    }
                    // Only log if lastRecorded was already initialized (avoid backfilling ancient exits on first install)
                    if (lastRecorded > 0L) {
                        val reasonCode = exitReasonToShortCode(exitInfo.reason)
                        Timber.w("Recorded historical process exit: reason=$reasonCode (${exitInfo.reason}), description=${exitInfo.description}")
                        logHealthEvent(context, "EXIT_$reasonCode", exitTs)
                    }
                }
            }

            if (maxTimestamp > lastRecorded) {
                preferences.lastRecordedExitTimestamp = maxTimestamp
            } else if (lastRecorded == 0L) {
                preferences.lastRecordedExitTimestamp = Instant.now().toEpochMilli()
            }
        } catch (e: Exception) {
            Timber.w("Could not read historical process exit reasons: ${e.message}")
        }
    }

    private fun exitReasonToShortCode(reason: Int): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return "UNKNOWN"
        return when (reason) {
            ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEM"
            ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESS_RES"
            ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQ"
            ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOP"
            ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "PERM_CHG"
            ApplicationExitInfo.REASON_CRASH -> "CRASH"
            ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NAT"
            ApplicationExitInfo.REASON_ANR -> "ANR"
            ApplicationExitInfo.REASON_SIGNALED -> "SIGNAL"
            ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "DEP_DIED"
            ApplicationExitInfo.REASON_OTHER -> "OS_OTHER"
            14 -> "FREEZER" // ApplicationExitInfo.REASON_FREEZER (API 31+)
            15 -> "PKG_STATE" // ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE (API 33+)
            16 -> "PKG_UPD" // ApplicationExitInfo.REASON_PACKAGE_UPDATED (API 33+)
            else -> "CODE_$reason"
        }
    }

    fun makeServiceForeground(
        context: Context,
        intent: Intent = Intent(context, ReadingsService::class.java)
    ): Boolean {
        val isStopOrPause = intent.hasExtra("killSignal") || intent.hasExtra("pauseSignal")
        val isScreenOffFlush = intent.getBooleanExtra("screen_state", false) && ReadingsService.isServiceRunning
        val bypassGates = isStopOrPause || isScreenOffFlush
        if ((preferences.isDataCollectionPaused || !isDeviceRegistered()) && !bypassGates) {
            return false
        }

        val activityPermResult: Int =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ContextCompat.checkSelfPermission(context, Manifest.permission.ACTIVITY_RECOGNITION)
            } else {
                PackageManager.PERMISSION_GRANTED
            }
        if (activityPermResult != PackageManager.PERMISSION_GRANTED && !bypassGates) {
            Timber.tag("RESTARTER").d("PERMISSION IS NOT ENABLED WE NEED TO ASK")
            val notification = activityPermissionNotification.createNotification(
                context,
                context.getString(R.string.notification_channel_id_qa)
            )
            val notificationManager =
                context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            notificationManager?.notify(1, notification)
            return false
        }

        // If the service is already running in foreground or we are delivering a stop/pause/flush signal,
        // deliver the intent directly.
        if (bypassGates || ReadingsService.isServiceRunning) {
            return startForegroundServiceDirect(context, intent)
        }

        // When starting/restarting from background and SYSTEM_ALERT_WINDOW is granted, attach the
        // overlay first and start the service once the overlay window is View.VISIBLE (or arm it
        // for the next screen wake if the display is currently off).
        if (canDraw(context)) {
            Actuator.getInstance(context.applicationContext)
                .ensureOverlayAndStartService(context.applicationContext, intent)
            return true
        }

        return startForegroundServiceDirect(context, intent)
    }

    internal fun startForegroundServiceDirect(
        context: Context,
        intent: Intent = Intent(context, ReadingsService::class.java)
    ): Boolean {
        return try {
            val isStopOrPause = intent.hasExtra("killSignal") || intent.hasExtra("pauseSignal")
            val isScreenOffFlush = intent.getBooleanExtra("screen_state", false) && ReadingsService.isServiceRunning
            val bypassGates = isStopOrPause || isScreenOffFlush
            if ((!preferences.isDataCollectionPaused && isDeviceRegistered()) || bypassGates) {
                val result: Int =
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        ContextCompat.checkSelfPermission(context, Manifest.permission.ACTIVITY_RECOGNITION)
                    } else {
                        PackageManager.PERMISSION_GRANTED
                    }
                if (result == PackageManager.PERMISSION_GRANTED || bypassGates) {
                    ContextCompat.startForegroundService(context, intent)
                } else {
                    Timber.tag("RESTARTER").d("PERMISSION IS NOT ENABLED WE NEED TO ASK")
                    val notification = activityPermissionNotification.createNotification(
                        context,
                        context.getString(R.string.notification_channel_id_qa)
                    )
                    val notificationManager =
                        context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                    notificationManager?.notify(1, notification)
                }
            }
            true
        } catch (e: Exception) {
            // This means that the foreground service cannot be started from background, either turn
            // off the battery optimization, or send a notification to reopen the app so that the
            // foreground can start again. The only problem is that this is via the SDK and not via
            // the app so it is problematic for customization.
            Log.e("QAPrivate", "${e.localizedMessage}")
            logHealthEvent(context, "FGS_BLOCKED")
            val notification = restartedRequiredNotification.createNotification(
                context,
                context.getString(R.string.notification_channel_id_qa)
            )
            val notificationManager =
                context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            notificationManager?.notify(1, notification)
            try {
                Firebase.crashlytics.setUserId(deviceID)
                Firebase.crashlytics.setCustomKeys {
                    key("location", "QAPrivate")
                    key("method", "makeServiceForeground")
                    key("canDraw", canDraw(context))
                    key("canUsage", canUsage(context))
                }
                Firebase.crashlytics.recordException(e)
            } catch (ex: Exception) {
                Timber.w("Firebase Crashlytics not available: ${ex.message}")
            }
            false
        }
    }

    fun updateBasicInfo(
        newYearOfBirth: Int,
        newGender: QA.Gender,
        newSelfDeclaredHealthy: Boolean
    ) {
        identityRepository.updateBasicInfo(newYearOfBirth, newGender, newSelfDeclaredHealthy)
    }

    suspend fun updateOldPassword(newPassword: String) = identityRepository.updateOldPassword(newPassword)

    fun executeOldToNewAPIMigration(scope: CoroutineScope) {
        // If password is not empty it means I was born with the new API, so no need to make the migration
        if (!preferences.oldToNewAPIMigrationDone && preferences.password.isEmpty()) {
            preferences.oldToNewAPIMigrationDone = true
            preferences.password = BuildConfig.QA_SAMPLE_PASSWORD
            // this can be done because the deviceID is the same as the IAM identity
            preferences.identityId = preferences.deviceID

            // this assumes the migration has ben done and the new DB is aware of this device
            // Note: There could be some cases when a device has registered with the old API and
            // then updated the app before the migration was done. This is a rare case since we are
            // going to run the migration daily and we don't have that many devices yet. And since
            // this would apply only to new devices, if we have to tell them to just wait for the
            // new app to drop for them then it's not a lot of data lost.
            preferences.isDeviceRegistered = true
            preferences.areCredentialsRegistered = true
//            preferences.isOauthActivated = true
            // auth needs to be activate so to create the jwk, this mean that the device upon first
            // call to the API will receive a 401 and will proceed to login and.

            // this will allow us to re-sync all apps from the phone without the need to do the
            // manual migration for them

            scope.launch {
                deviceRepository.deleteLocalStudies()
                identityRepository.checkRegisteredStatus()
                try {
                    val associatedIdentity = identityRepository.getIdentity("OldToNewAPIMigration")
                    Timber.d("ID $associatedIdentity")
                    associatedIdentity.identityId?.let {
                        preferences.identityId = it
                        preferences.isOauthActivated = false
                        identityRepository.checkRegisteredStatus()
                    }

                    deviceRepository.resetAppCodesSyncStatus()
                    journalRepository.resetJournalSyncStatus()
                } catch (e: QASDKException) {
                    Firebase.crashlytics.recordException(e)
                    Timber.e(e.toString())
                    Timber.e( "Device is updating but migration was not yet done for this device")
                }
            }
        }
    }

    fun executeOldToNewDBMigration(
        databaseHelper: DatabaseHelper,
        scope: CoroutineScope
    ) {

        val sqLiteDatabase = databaseHelper.writableDatabase
        var cursor: Cursor

        Timber.tag("BroadCastReceiver")
            .i("preferences.oldToNewDBMigrationDone ${preferences.oldToNewDBMigrationDone}")

        if (!preferences.oldToNewDBMigrationDone) {

            cursor = sqLiteDatabase.query(
                LookUp.TABLE_TAPS, null, null, null, null, null, null
            )
            val hourlyTapsEntities = mutableListOf<HourlyTapsEntity>()
            while (cursor.moveToNext()) {
                hourlyTapsEntities.add(
                    HourlyTapsEntity(
                        0,
                        cursor.getString(cursor.getColumnIndexOrThrow(LookUp.COLUMN_DATE)),
                        cursor.getInt(cursor.getColumnIndexOrThrow(LookUp.COLUMN_HOUR)),
                        cursor.getInt(cursor.getColumnIndexOrThrow(LookUp.NUMBER_TAPS)),
                        cursor.getFloat(cursor.getColumnIndexOrThrow(LookUp.COLUMN_SPEED)),
                    )
                )
            }
            cursor.close()
            Timber.tag("BroadCastReceiver").i("Inserting into taps (${hourlyTapsEntities.size})")
            scope.launch { deviceRepository.insertOrUpdateHourlyTapsEntity(hourlyTapsEntities) }
            cursor = sqLiteDatabase.query(
                LookUp.TABLE_APP_CODE, null, null, null, null, null, null
            )
            val appCodes = mutableListOf<CodeOfApp>()
            while (cursor.moveToNext()) {
                appCodes.add(
                    CodeOfApp(
                        cursor.getInt(cursor.getColumnIndexOrThrow("_id")),
                        cursor.getString(cursor.getColumnIndexOrThrow(LookUp.COLUMN_APP_NAME)),
                        cursor.getInt(cursor.getColumnIndexOrThrow(LookUp.COLUMN_IS_SYNC)),
                    )
                )
            }
            cursor.close()
            Timber.tag("BroadCastReceiver").i("Moving (${appCodes.size}) apps")
            scope.launch { deviceRepository.insertOrUpdateAppCode(appCodes) }

            cursor = sqLiteDatabase.query(
                LookUp.TABLE_RECORDS,
                arrayOf(
                    LookUp.COLUMN_UUI,
                    LookUp.AGE,
                    LookUp.GENDER,
                    LookUp.SELF_DECLARED_HEALTHY,
                    LookUp.COLUMN_AUTH_CODE
                ),
                null,
                null,
                null,
                null,
                null
            )

            if (cursor.moveToNext()) {
                if (cursor.getColumnIndex(LookUp.COLUMN_AUTH_CODE) >= 0) {
                    preferences.apiKey =
                        cursor.getString(cursor.getColumnIndexOrThrow(LookUp.COLUMN_AUTH_CODE))
                }

                if (cursor.getColumnIndex(LookUp.COLUMN_UUI) >= 0) {
                    preferences.deviceID =
                        cursor.getString(cursor.getColumnIndexOrThrow(LookUp.COLUMN_UUI))
                }
                if (cursor.getColumnIndex(LookUp.AGE) >= 0) {
                    preferences.yearOfBirth =
                        cursor.getString(cursor.getColumnIndexOrThrow(LookUp.AGE))
                            .toInt()
                }
                if (cursor.getColumnIndex(LookUp.GENDER) >= 0) {
                    preferences.gender =
                        QA.Gender.fromInt(cursor.getInt(cursor.getColumnIndexOrThrow(LookUp.GENDER)))
                            ?: QA.Gender.UNKNOWN
                }
                if (cursor.getColumnIndex(LookUp.SELF_DECLARED_HEALTHY) >= 0) {
                    preferences.selfDeclaredHealthy =
                        cursor.getInt(cursor.getColumnIndexOrThrow(LookUp.SELF_DECLARED_HEALTHY)) == 1
                }
            }
            cursor.close()
            preferences.oldToNewDBMigrationDone = true
        }
    }

    @Throws(QASDKException::class)
    suspend fun getConnectedDevices(): List<String> {
        return deviceRepository.getConnectedDevices()
    }

    fun <T>getCognitiveTestResults(testType: CognitiveTest<T>): Flow<List<CognitiveTestResult<T>>> {
        return cognitiveTestRepository.getCognitiveTestResults(testType)
    }

    suspend fun <T>saveCognitiveTestResult(
        testType: CognitiveTest<T>,
        testResult: T,
        timestamp: Long = System.currentTimeMillis(),
        localTime: String = Instant.now().toString()
    ) {
        val gson = com.google.gson.Gson()
        val resultJson = gson.toJson(testResult)
        val entity = com.quantactions.sdk.data.entity.CognitiveTestEntity(
            testType = testType.id,
            results = resultJson,
            timestamp = timestamp,
            localTime = localTime,
            sync = 0
        )
        return cognitiveTestRepository.submitCognitiveTestResponse(testType, entity)
    }
}
