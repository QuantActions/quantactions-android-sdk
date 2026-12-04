package com.quantactions.sdk.data.api

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import com.quantactions.sdk.BasicInfo
import com.quantactions.sdk.CapabilitiesManager
import com.quantactions.sdk.ManagePref2
import com.quantactions.sdk.QA
import com.quantactions.sdk.QAPrivate
import com.quantactions.sdk.data.local.MVPRoomDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.util.Date
import java.util.concurrent.CopyOnWriteArrayList

/**
 * End-to-end MockWebServer contract tests for QAPrivate.init, CapabilitiesManager,
 * StudyRepository participation retrieval, and TokenAuthenticator.
 * Prevents future refactors from silently dropping critical startup/auth network calls.
 */
@RunWith(RobolectricTestRunner::class)
class QAPrivateInitContractTest {

    private lateinit var context: Context
    private lateinit var server: MockWebServer
    private lateinit var publicKey: RSAPublicKey
    private lateinit var privateKey: RSAPrivateKey
    private lateinit var preferences: ManagePref2
    private lateinit var networkManager: NetworkManager
    private lateinit var qaPrivate: QAPrivate
    private val recordedRequests = CopyOnWriteArrayList<RecordedRequest>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        try {
            WorkManager.initialize(context, Configuration.Builder().build())
        } catch (_: IllegalStateException) {
            // Already initialized in this Robolectric process
        }

        resetSingleton(QAPrivate::class.java, "INSTANCE")
        resetSingleton(NetworkManager::class.java, "INSTANCE")

        val keyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        publicKey = keyPair.public as RSAPublicKey
        privateKey = keyPair.private as RSAPrivateKey

        server = MockWebServer()
        server.start()
        recordedRequests.clear()

        preferences = ManagePref2.getInstance(context)
        clearManagePref2(preferences)
        runBlocking(Dispatchers.IO) {
            MVPRoomDatabase.getDatabase(context).clearAllTables()
        }

        networkManager = NetworkManager.getInstance(context, preferences)
        networkManager.baseUrl = server.url("/").toString()
        injectTestPublicKey(networkManager.capabilitiesManager, publicKey)

        qaPrivate = QAPrivate.getInstance(context)
    }

    @After
    fun tearDown() {
        if (::server.isInitialized) server.shutdown()
        if (::preferences.isInitialized) clearManagePref2(preferences)
        runBlocking(Dispatchers.IO) {
            MVPRoomDatabase.getDatabase(context).clearAllTables()
        }
        resetSingleton(QAPrivate::class.java, "INSTANCE")
        resetSingleton(NetworkManager::class.java, "INSTANCE")
    }

    @Test
    fun returningInitFetchesCapabilitiesAndParticipationsEvenWithoutDeviceId() = runBlocking {
        val identityId = "id-returning-1"
        val participationId = "part-returning-1"
        preferences.identityId = identityId
        preferences.password = "secret"
        preferences.isOauthActivated = true
        preferences.areCredentialsRegistered = true
        preferences.deviceID = "" // Device not registered yet, but OAuth is active
        preferences.saveAccessTokens(accessToken = "valid-access", refreshToken = "valid-refresh")

        val jwt = signedCapabilitiesJwt("raw", "export")
        server.dispatcher = recordingDispatcher { req ->
            when {
                req.path == "/flows/capabilities" ->
                    MockResponse().setResponseCode(200).setBody("""{"token":"$jwt"}""")
                req.path?.startsWith("/flows/identities/$identityId/participations") == true ->
                    MockResponse().setResponseCode(200).setBody(participationJson(participationId, "study-1"))
                req.path?.contains("/questionnaires") == true ->
                    MockResponse().setResponseCode(200).setBody("[]")
                else -> MockResponse().setResponseCode(404)
            }
        }

        val isFirstLaunch = qaPrivate.init(context, "api-key-raw", BasicInfo(1991, QA.Gender.MALE))

        assertFalse(isFirstLaunch)
        assertTrue("Expected raw capability to be populated on init", qaPrivate.hasFeature("raw"))
        assertEquals(participationId, preferences.participationId)
        val storedStudies = withContext(Dispatchers.IO) { qaPrivate.studyRepo.getStudies() }
        assertTrue("Expected study-1 persisted in Room", storedStudies.any { it.cohortId == "study-1" })
        val subscriptions = qaPrivate.subscription()
        assertEquals(listOf(participationId), subscriptions.map { it.subscriptionId })

        val capReq = recordedRequests.firstOrNull { it.path == "/flows/capabilities" }
        assertTrue("Expected GET /flows/capabilities", capReq != null)
        assertEquals("api-key-raw", capReq?.getHeader("x-api-key"))
        assertTrue(
            "Expected GET /flows/identities/$identityId/participations",
            recordedRequests.any { it.path?.startsWith("/flows/identities/$identityId/participations") == true }
        )
    }

    @Test
    fun firstLaunchWithExistingIdentityFetchesCapabilitiesAndParticipations() = runBlocking(Dispatchers.IO) {
        val identityId = "id-existing-2"
        val participationId = "part-existing-2"
        val jwt = signedCapabilitiesJwt("raw")

        server.dispatcher = recordingDispatcher { req ->
            when {
                req.path == "/flows/capabilities" ->
                    MockResponse().setResponseCode(200).setBody("""{"token":"$jwt"}""")
                req.path == "/flows/identities/$identityId" ->
                    MockResponse().setResponseCode(200).setBody(
                        """{"identityId":"$identityId","gender":"M","yearOfBirth":1991,"selfDeclaredHealthy":true}"""
                    )
                req.path == "/flows/identities/$identityId/devices/specifications" ->
                    MockResponse().setResponseCode(200).setBody(
                        """{"id":"spec-1","hardwareModel":"Pixel","hardwareVendor":"Google"}"""
                    )
                req.path == "/flows/identities/$identityId/devices" ->
                    MockResponse().setResponseCode(200).setBody("""{"id":"dev-1"}""")
                req.path?.startsWith("/flows/identities/$identityId/journals/events/types") == true ->
                    MockResponse().setResponseCode(200).setBody("[]")
                req.path?.startsWith("/flows/identities/$identityId/participations") == true ->
                    MockResponse().setResponseCode(200).setBody(participationJson(participationId, "study-2"))
                req.path?.contains("/questionnaires") == true ->
                    MockResponse().setResponseCode(200).setBody("[]")
                else -> MockResponse().setResponseCode(404)
            }
        }

        val isFirstLaunch = qaPrivate.init(
            context = context,
            authCode = "api-key-existing",
            basicInfo = BasicInfo(1991, QA.Gender.MALE),
            identityId = identityId,
            password = "existing-password"
        )

        assertTrue(isFirstLaunch)
        assertTrue(qaPrivate.hasFeature("raw"))
        assertEquals("dev-1", preferences.deviceID)
        assertEquals(participationId, preferences.participationId)
        assertTrue("Expected study-2 persisted in Room", qaPrivate.studyRepo.getStudies().any { it.cohortId == "study-2" })
        assertTrue(
            "Expected participations call on existing-identity first launch",
            recordedRequests.any { it.path?.startsWith("/flows/identities/$identityId/participations") == true }
        )
    }

    @Test
    fun initDegradesGracefullyWhenCapabilitiesEndpointFailsAndPreservesCachedToken() = runBlocking(Dispatchers.IO) {
        val identityId = "id-offline-3"
        preferences.identityId = identityId
        preferences.password = "secret"
        preferences.isOauthActivated = true
        preferences.deviceID = "dev-3"

        // Pre-seed a valid capabilities token via an initial online fetch.
        val validJwt = signedCapabilitiesJwt("raw")
        server.dispatcher = recordingDispatcher { req ->
            when {
                req.path == "/flows/capabilities" ->
                    MockResponse().setResponseCode(200).setBody("""{"token":"$validJwt"}""")
                req.path?.startsWith("/flows/identities/$identityId/participations") == true ->
                    MockResponse().setResponseCode(200).setBody("[]")
                else -> MockResponse().setResponseCode(404)
            }
        }
        qaPrivate.init(context, "api-key-3", BasicInfo(1991, QA.Gender.MALE))
        assertTrue(qaPrivate.hasFeature("raw"))

        // Subsequent init hits 500 on capabilities: must not crash or wipe cached token.
        server.dispatcher = recordingDispatcher { MockResponse().setResponseCode(500) }

        qaPrivate.init(context, "api-key-3", BasicInfo(1991, QA.Gender.MALE))
        assertTrue("Cached valid capabilities token must survive transient 500", qaPrivate.hasFeature("raw"))
    }

    @Test
    fun tokenAuthenticatorRefreshesCapabilitiesAndRetriesOn401() = runBlocking(Dispatchers.IO) {
        val identityId = "id-401-4"
        preferences.identityId = identityId
        preferences.password = "secret"
        preferences.areCredentialsRegistered = true
        preferences.isOauthActivated = true
        preferences.saveAccessTokens(accessToken = null, refreshToken = null)

        val jwt = signedCapabilitiesJwt("raw")
        var participationsAttempts = 0
        server.dispatcher = recordingDispatcher { req ->
            when {
                req.path?.startsWith("/flows/identities/$identityId/participations") == true -> {
                    participationsAttempts += 1
                    if (participationsAttempts == 1) {
                        MockResponse().setResponseCode(401)
                    } else {
                        MockResponse().setResponseCode(200).setBody(participationJson("part-401", "study-4"))
                    }
                }
                req.path == "/flows/capabilities" ->
                    MockResponse().setResponseCode(200).setBody("""{"token":"$jwt"}""")
                req.path == "/flows/oauth" ->
                    MockResponse()
                        .setResponseCode(200)
                        .addHeader("Set-Cookie", "accessToken=fresh-access; Path=/")
                        .addHeader("Set-Cookie", "refreshToken=fresh-refresh; Path=/")
                req.path?.contains("/questionnaires") == true ->
                    MockResponse().setResponseCode(200).setBody("[]")
                else -> MockResponse().setResponseCode(404)
            }
        }

        networkManager.initServices("api-key-401")
        qaPrivate.studyRepo.getSubscriptions()

        assertEquals(2, participationsAttempts)
        val participationReqs = recordedRequests.filter {
            it.path?.startsWith("/flows/identities/$identityId/participations") == true
        }
        assertEquals(2, participationReqs.size)
        assertTrue(
            "Expected retried request to carry fresh accessToken cookie",
            participationReqs[1].getHeader("Cookie")?.contains("accessToken=fresh-access") == true
        )
        assertTrue(qaPrivate.hasFeature("raw"))
        assertEquals("part-401", preferences.participationId)
        assertTrue(recordedRequests.any { it.path == "/flows/capabilities" })
        assertTrue(recordedRequests.any { it.path == "/flows/oauth" })
    }

    private fun recordingDispatcher(handler: (RecordedRequest) -> MockResponse): Dispatcher {
        return object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                recordedRequests.add(request)
                return handler(request)
            }
        }
    }

    private fun signedCapabilitiesJwt(vararg features: String): String {
        val expiresAt = Date(System.currentTimeMillis() + 24L * 60L * 60L * 1000L)
        return JWT.create()
            .withIssuer("Quantactions")
            .withAudience("quantactions-sdk")
            .withJWTId("test-jti")
            .withArrayClaim("features", features)
            .withExpiresAt(expiresAt)
            .sign(Algorithm.RSA256(publicKey, privateKey))
    }

    private fun participationJson(participationId: String, studyId: String): String =
        """[{"id":"$participationId","studyId":"$studyId","study":{"id":"$studyId","name":"Test Study","privacyPolicy":"https://example.com","privacyPolicyDate":"2026-01-01T00:00:00Z","organisationId":"org-1","created":"2026-01-01T00:00:00Z","enableWithdraw":true,"enableSyncOnScreenOff":false,"enableAppIdAccess":true,"enableDeviceIdAccess":true,"enableDeviceNotes":false,"enableDrawOverAccess":true,"enableHighGpsResolution":false,"enableLocationAccess":false,"enableRawDataAccess":true,"enableStudyIdSignUp":true,"enableCognitiveTests":false}}]"""

    private fun injectTestPublicKey(manager: CapabilitiesManager, key: RSAPublicKey) {
        val delegateField = CapabilitiesManager::class.java.getDeclaredField("publicKey\$delegate")
        delegateField.isAccessible = true
        delegateField.set(manager, lazyOf(key))
    }

    private fun resetSingleton(clazz: Class<*>, fieldName: String) {
        val field = clazz.getDeclaredField(fieldName)
        field.isAccessible = true
        field.set(null, null)
    }

    private fun clearManagePref2(prefs: ManagePref2) {
        val field = ManagePref2::class.java.getDeclaredField("sharedPref")
        field.isAccessible = true
        (field.get(prefs) as SharedPreferences).edit().clear().commit()
    }
}
