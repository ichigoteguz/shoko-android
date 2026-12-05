package dev.shoko.remote

import android.content.Context
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import dev.shoko.remote.anidb.serveAniDbFixture
import dev.shoko.remote.data.CredentialStore
import dev.shoko.remote.data.PendingGroup
import dev.shoko.remote.data.SelectedFile
import dev.shoko.remote.data.Workspace
import dev.shoko.remote.data.WorkspaceEntity
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** All network calls in this test go to a server inside the instrumented test process. */
class AppSmokeTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val dumped = AtomicBoolean(false)
    private val recognized = AtomicBoolean(false)
    private val otherRelease = AtomicBoolean(false)
    private val serverVersion = AtomicReference("6.0.1")
    private val signInRequests = AtomicInteger(0)
    private val dumpRequests = AtomicInteger(0)
    private val rescanRequests = AtomicInteger(0)
    private val fileListRequests = AtomicInteger(0)
    private val animeQueries = CopyOnWriteArrayList<String>()
    private val releaseName = "[SubsPlease] Sousou no Frieren - 01 (1080p) [DEADBEEF].mkv"
    private val otherFileName = "Another release.mkv"
    private val ed2k = "0123456789ABCDEF0123456789ABCDEF"
    private lateinit var server: MockWebServer
    private var scenario: ActivityScenario<MainActivity>? = null

    @Before fun setup() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        // This is isolated emulator/test-app state, never a production Shoko server.
        context.getSharedPreferences("server-session", Context.MODE_PRIVATE).edit().clear().commit()
        runBlocking(Dispatchers.IO) { (context.applicationContext as ShokoApplication).database.clearAllTables() }
        server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.requestUrl?.encodedPath.orEmpty()
                    if (path == "/api/v3/Auth/SignIn" && request.method == "POST") {
                        signInRequests.incrementAndGet()
                        val body = Json.parseToJsonElement(request.body.readUtf8())
                        return if (body == Json.parseToJsonElement("""{"User":"Default","Password":"","Device":"Shoko Remote Android"}""")) {
                            json("""{"Token":"instrumentation-only"}""")
                        } else MockResponse().setResponseCode(400)
                    }
                    if (path == "/api/v3/Init/Version") return json("""{"Server":{"Version":"${serverVersion.get()}"}}""")
                    if (path.startsWith("/signalr/")) return MockResponse().setResponseCode(404)
                    if (request.getHeader("apikey") != "instrumentation-only") return MockResponse().setResponseCode(401)
                    return when {
                        path == "/api/v3/File" -> {
                            fileListRequests.incrementAndGet()
                            if (recognized.get()) json("""{"Total":0,"List":[]}""")
                            else json("""{"Total":1,"List":[${fileJson()}]}""")
                        }
                        path == "/api/v3/File/42" && request.requestUrl?.queryParameter("include") == "ReleaseInfo" -> json(fileJson())
                        path == "/api/v3/File/43" -> json("""{"ID":43}""")
                        path == "/api/v3/Series/AniDB/Search" -> {
                            animeQueries += request.requestUrl!!.queryParameter("query").orEmpty()
                            json("""{"Total":1,"List":[{"ID":99,"Title":"Sousou no Frieren"}]}""")
                        }
                        path == "/api/v3/AVDump/Status" -> json("""{"Installed":true,"InstalledVersion":"3","ExpectedVersion":"3"}""")
                        path == "/api/v3/AVDump/DumpFiles" && request.method == "POST" -> {
                            dumpRequests.incrementAndGet()
                            dumped.set(true)
                            MockResponse().setResponseCode(200)
                        }
                        path == "/api/v3/File/42/Rescan" && request.method == "POST" -> {
                            rescanRequests.incrementAndGet()
                            recognized.set(true)
                            MockResponse().setResponseCode(200)
                        }
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            start()
        }
        scenario = ActivityScenario.launch(MainActivity::class.java)
    }

    @After fun teardown() {
        scenario?.close()
        server.shutdown()
    }

    @Test fun passwordlessLoginSelectionDumpAndRecovery() {
        login()
        assertSelectedTab("Files")
        compose.onNodeWithText(releaseName).performClick()
        compose.onNodeWithText("1 selected").assertExists()
        compose.onNodeWithText("Continue").performScrollTo().performClick()
        awaitText("Run AVDump")
        assertSelectedTab("AVDump")
        compose.onNodeWithText("Choose files for AniDB").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Select $releaseName for AniDB").performScrollTo().performClick()
        compose.onNodeWithText("Run AVDump").performScrollTo().performClick()
        compose.onNodeWithText("Dump selected public releases?").assertExists()
        compose.onAllNodesWithText("Run AVDump").onLast().performClick()
        compose.waitUntil(20_000) { dumpRequests.get() == 1 }
        compose.waitUntil(20_000) {
            runCatching { compose.onNodeWithText("Refresh").assertIsEnabled() }.isSuccess
        }
        compose.onNodeWithText("Refresh").performClick()
        compose.waitUntil(20_000) {
            runCatching { compose.onNodeWithText("Choose files for AniDB").assertIsEnabled() }.isSuccess
        }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        runBlocking {
            withTimeout(10_000) {
                while (withContext(Dispatchers.IO) {
                    (context.applicationContext as ShokoApplication).database.workspace().load()?.payload?.contains("Dumped") != true
                }) delay(50)
            }
        }
        scenario!!.close()
        scenario = ActivityScenario.launch(MainActivity::class.java)
        awaitText("Choose files for AniDB")
        compose.onNodeWithText("Choose files for AniDB").assertIsEnabled()
        assertEquals(1, signInRequests.get())
        // Restoring state must only read status, never repeat an already accepted write.
        assertEquals(1, dumpRequests.get())
        compose.onNodeWithText("Choose files for AniDB").performScrollTo().performClick()
        awaitText("AniDB #99")
        assertSelectedTab("AniDB")
        compose.onNodeWithText("Anime title or AniDB ID").assertTextContains("Sousou no Frieren")
        // Results appear without pressing Find anime; restarting the Activity must not repeat it.
        assertEquals(listOf("Sousou no Frieren"), animeQueries.toList())
        scenario!!.recreate()
        awaitText("AniDB #99")
        assertSelectedTab("AniDB")
        compose.onNodeWithText("Anime title or AniDB ID").assertTextContains("Sousou no Frieren")
        assertEquals(1, animeQueries.size)
    }

    @Test fun legacyVersionOffersArchiveWithoutSigningIn() {
        serverVersion.set("5.3.3")
        enterLogin()
        awaitText("For Shoko Server 5.3.3, use Shoko Remote 0.1.7.", substring = true)
        compose.onNodeWithText("Get Shoko Remote for Server 5.3.3").performScrollTo().assertHasClickAction()
        assertEquals(0, signInRequests.get())
    }

    @Test fun restoredPendingGroupWaitsForAniDbReleaseAfterRescan() {
        otherRelease.set(true)
        restoreWorkspace(Workspace(
            selected = listOf(SelectedFile(42, releaseName, 780552997, ed2k, status = "Dumped")),
            page = "dump",
            anidbSelection = emptyList(),
            pendingGroups = listOf(PendingGroup("pending-test", 99, "Sousou no Frieren", listOf(42))),
        ))
        awaitText("0 / 1 recognized by Shoko")
        compose.onNodeWithText("Queue another recognition check").performScrollTo().performClick()
        awaitText("All clear here")
        assertSelectedTab("Files")
        assertEquals(1, rescanRequests.get())
        assertEquals(0, signInRequests.get())
    }

    @Test fun refreshingDumpHidesRecognizedFilesWhileOtherFilesStayInThePool() {
        dumped.set(true)
        restoreWorkspace(Workspace(
            selected = listOf(
                SelectedFile(42, releaseName, 780552997, ed2k, status = "Dumped"),
                SelectedFile(43, otherFileName, 100, "FEDCBA9876543210FEDCBA9876543210"),
            ),
            page = "dump",
            anidbSelection = listOf(42, 43),
        ))
        awaitText("1 / 2 dumped")
        compose.onNodeWithText("2 selected for AniDB").assertExists()
        awaitText(releaseName)

        recognized.set(true)
        compose.onNodeWithText("Refresh").performClick()

        awaitText("0 / 1 dumped")
        awaitText(otherFileName)
        compose.onNodeWithText("1 selected for AniDB").assertExists()
        compose.onNodeWithText(releaseName).assertDoesNotExist()
        assertSelectedTab("AVDump")
        assertEquals(0, rescanRequests.get())
    }

    @Test fun returningToFilesRefreshesAutomaticallyAndRecognizedPoolStartsFresh() {
        login()
        val initialReads = fileListRequests.get()
        compose.onNodeWithText("AVDump", useUnmergedTree = false).performClick()
        awaitText("Choose your files first")
        compose.onNodeWithText("Files").performClick()
        compose.waitUntil(20_000) { fileListRequests.get() > initialReads }
        awaitText(releaseName)
        compose.onNodeWithText(releaseName).performClick()
        compose.onNodeWithText("Continue").performScrollTo().performClick()
        awaitText("Run AVDump")
        assertSelectedTab("AVDump")
        val readsBeforeRecognition = fileListRequests.get()
        recognized.set(true)
        // Let foreground recognition polling perform the automatic navigation.
        // A Refresh tap here could hide a stale selected-tab bug on this path.
        awaitText("Unrecognized files")
        compose.waitUntil(20_000) { fileListRequests.get() > readsBeforeRecognition }
        awaitText("All clear here")
        compose.onNodeWithText("0 selected").assertExists()
        compose.onNodeWithText(releaseName).assertDoesNotExist()
        assertSelectedTab("Files")
        compose.onNode(isSelectable() and hasText("AVDump")).assertIsNotSelected()
        assertEquals(0, dumpRequests.get())
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        runBlocking {
            withTimeout(10_000) {
                while (withContext(Dispatchers.IO) {
                    val payload = (context.applicationContext as ShokoApplication).database.workspace().load()?.payload
                    payload == null || !payload.contains("\"selected\":[]") || !payload.contains("\"page\":\"files\"")
                }) delay(50)
            }
        }
        scenario!!.recreate()
        awaitText("Unrecognized files")
        assertSelectedTab("Files")
    }

    @Test fun bottomNavigationFollowsManualAndGuardedPageChanges() {
        login()
        assertSelectedTab("Files")

        compose.onNode(isSelectable() and hasText("AVDump")).performClick()
        awaitText("Choose your files first")
        assertSelectedTab("AVDump")

        // With no ready subset, the AniDB tab redirects to the actual AVDump page.
        compose.onNode(isSelectable() and hasText("AniDB")).performClick()
        awaitText("Finish AVDump for the selected files before adding them to AniDB.")
        assertSelectedTab("AVDump")
        compose.onNode(isSelectable() and hasText("AniDB")).assertIsNotSelected()

        compose.onNode(isSelectable() and hasText("Activity")).performClick()
        awaitText("A record of your batch requests and confirmed progress.")
        assertSelectedTab("Activity")

        compose.onNode(isSelectable() and hasText("Files")).performClick()
        awaitText("Unrecognized files")
        assertSelectedTab("Files")
    }

    @Test fun addFilesShowsProgressDirectlyBelowTheButton() {
        dumped.set(true)
        restoreWorkspace(Workspace(
            selected = listOf(SelectedFile(42, releaseName, 780552997, ed2k, status = "Dumped")),
            page = "add",
            anidbSelection = listOf(42),
        ))
        awaitText("Choose the anime")
        lateinit var model: MainViewModel
        scenario!!.onActivity { activity ->
            model = ViewModelProvider(activity)[MainViewModel::class.java]
            model.aniDb.serveAniDbFixture()
            model.chooseAnime(1, "Fixture anime")
        }
        compose.waitUntil(20_000) { model.aniDb.snapshot.value.status == "form" }
        val list = compose.onNode(hasScrollToIndexAction())
        list.performScrollToNode(hasText("Next"))
        compose.onNodeWithText("Next").assertIsEnabled().performClick()
        compose.waitUntil(20_000) { model.state.value.workspace.draft.review.isNotEmpty() }
        list.performScrollToNode(hasText("I submitted · check Shoko"))

        scenario!!.onActivity {
            model.aniDb.webView.evaluateJavascript("window.holdFixtureSubmission = true", null)
        }
        val addFiles = compose.onNodeWithText("Add Files")
        val progress = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo))
        progress.assertDoesNotExist()
        addFiles.assertIsDisplayed().assertIsEnabled().performClick()
        compose.waitUntil(20_000) { model.aniDb.actionBusy.value && !model.state.value.editorBusy }
        val status = compose.onNodeWithText("Submitting to AniDB…")
        addFiles.assertIsNotEnabled()
        progress.assertIsDisplayed()
        status.assertIsDisplayed()
        assertTrue(progress.fetchSemanticsNode().boundsInRoot.top >= addFiles.fetchSemanticsNode().boundsInRoot.bottom)
        assertTrue(status.fetchSemanticsNode().boundsInRoot.top >= progress.fetchSemanticsNode().boundsInRoot.bottom)
        assertTrue(compose.onNodeWithText("Review on AniDB").fetchSemanticsNode().boundsInRoot.top >= status.fetchSemanticsNode().boundsInRoot.bottom)

        scenario!!.onActivity {
            model.aniDb.webView.evaluateJavascript("window.finishFixtureSubmission()", null)
        }
        awaitText("Files added to AniDB")
        compose.onNodeWithText("1 file successfully added.").assertIsDisplayed()
        progress.assertDoesNotExist()
    }

    private fun assertSelectedTab(title: String) {
        compose.onAllNodes(isSelectable() and isSelected()).assertCountEquals(1)
        compose.onNode(isSelectable() and hasText(title)).assertIsSelected()
    }

    private fun restoreWorkspace(workspace: Workspace) {
        scenario!!.close()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val base = server.url("/").toString().trimEnd('/')
        runBlocking(Dispatchers.IO) {
            CredentialStore(context).save(base, "Default", "instrumentation-only")
            val payload = Json.encodeToString(workspace.copy(serverUrl = base))
            (context.applicationContext as ShokoApplication).database.workspace().save(WorkspaceEntity(payload = payload))
        }
        scenario = ActivityScenario.launch(MainActivity::class.java)
    }

    private fun login() {
        enterLogin()
        awaitText(releaseName)
    }

    private fun enterLogin() {
        awaitText("Connect to Shoko")
        compose.onNodeWithText("Server address").performTextInput(server.url("/").toString())
        compose.onNodeWithText("Shoko username").performTextInput("Default")
        // Empty passwords are valid in Shoko; this must be an enabled, reachable mobile action.
        compose.onNodeWithText("Connect to Shoko").performScrollTo().assertIsEnabled().performClick()
    }

    private fun awaitText(text: String, substring: Boolean = false) = compose.waitUntil(20_000) {
        compose.onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().isNotEmpty()
    }

    private fun fileJson(): String {
        val release = when {
            recognized.get() -> """{"ProviderName":"AniDB","ReleaseURI":"https://anidb.net/file/123"}"""
            otherRelease.get() -> """{"ProviderName":"Other","ReleaseURI":"https://example.org/file/123"}"""
            else -> "null"
        }
        val lastDumpedAt = if (dumped.get()) "\"2026-11-08T12:00:00Z\"" else "null"
        return """{"ID":42,"Size":780552997,"Hashes":[{"Type":"ED2K","Value":"$ed2k"}],"Locations":[{"RelativePath":"$releaseName"}],"AVDump":{"Status":null,"LastDumpedAt":$lastDumpedAt,"LastVersion":"3"},"Release":$release}"""
    }

    private fun json(value: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(value)
}
