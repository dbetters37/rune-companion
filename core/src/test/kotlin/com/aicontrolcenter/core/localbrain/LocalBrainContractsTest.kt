package com.aicontrolcenter.core.localbrain

import com.aicontrolcenter.core.AgentId
import com.aicontrolcenter.core.ModelId
import com.aicontrolcenter.core.ProviderId
import com.aicontrolcenter.core.agents.AgentKind
import com.aicontrolcenter.core.agents.AgentProfile
import com.aicontrolcenter.core.backup.BackupSettings
import com.aicontrolcenter.core.operator.OwnerResult
import com.aicontrolcenter.core.registry.Locality
import com.aicontrolcenter.core.registry.ModelProvider
import com.aicontrolcenter.core.registry.ModelSource
import com.aicontrolcenter.core.registry.ModelStatus
import com.aicontrolcenter.core.registry.ProviderKind
import com.aicontrolcenter.core.registry.effectiveLocality
import com.aicontrolcenter.core.settings.FrameworkSettings
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The pure parts of the on-phone contracts: what every side computes the same way. */
class LocalBrainContractsTest {
    private val worker = InstalledLocalModel(
        id = LocalModelId("worker-4b"), title = "Worker 4B", fileName = "worker-4b.gguf", path = "/data/brain/models/worker-4b.gguf",
        sizeBytes = 2_740_937_888, settings = LocalModelSettings(contextWindow = 16_384, answerCap = 2_048, windowMarginPercent = 20),
    )
    private val checker = InstalledLocalModel(
        id = LocalModelId("checker-e4b"), title = "Checker E4B", fileName = "checker-e4b.gguf", path = "/data/brain/models/checker-e4b.gguf",
        sizeBytes = 5_154_941_280, settings = LocalModelSettings(contextWindow = 8_192, answerCap = 2_048, windowMarginPercent = 10),
    )

    private fun agent(id: String, kind: AgentKind, model: String? = null, fallbacks: List<String> = emptyList()) = AgentProfile(
        id = AgentId(id), name = id.removePrefix("agt_").replaceFirstChar { it.uppercase() }, kind = kind,
        modelId = model?.let(::ModelId), fallbackModelIds = fallbacks.map(::ModelId), createdAt = 1, updatedAt = 1,
    )

    // --- the engine's spec and channel ---

    @Test
    fun `the app is told less than the engine's real window, by the model's own margin`() {
        assertEquals(13_107, worker.settings.toldWindow)
        assertEquals(7_372, checker.settings.toldWindow)
        assertEquals(8_192, LocalModelSettings(windowMarginPercent = 0).toldWindow)
        assertFailsWith<IllegalArgumentException> { LocalModelSettings(windowMarginPercent = 95) }
    }

    @Test
    fun `the spec of an installed model is the same whoever builds it`() {
        val spec = worker.toSpec()
        assertEquals(BrainSpec(LocalModelId("worker-4b"), "/data/brain/models/worker-4b.gguf", contextWindow = 16_384, answerCap = 2_048), spec)
        assertEquals(spec, worker.toSpec(), "an equal spec is what lets the provider and the test share one engine")
        assertEquals(6, worker.toSpec(threads = 6).threads)
        assertFailsWith<IllegalArgumentException> { spec.copy(contextWindow = 0) }
    }

    @Test
    fun `a loopback endpoint never prints its key and a socket file needs none`() {
        val loopback = BrainEndpoint.Loopback(port = 43_210, apiKey = "k".repeat(43))
        assertEquals("http://127.0.0.1:43210/v1", loopback.baseUrl)
        assertFalse("kkk" in loopback.toString())
        assertEquals(loopback, BrainEndpoint.Loopback(43_210, "k".repeat(43)))
        assertFailsWith<IllegalArgumentException> { BrainEndpoint.Loopback(43_210, " ") }
        val socket = BrainEndpoint.UnixSocket("/data/user/0/app/files/brain/brain0.sock")
        assertNull(socket.apiKey)
        assertEquals("http://127.0.0.1/v1", socket.baseUrl)
        assertEquals(BrainChannel.SOCKET_FILE, BrainChannel.of(socket))
        assertEquals(BrainChannel.LOOPBACK_WITH_KEY, BrainChannel.of(loopback))
        // Off the phone only loopback can be reached.
        assertTrue(BrainSockets.LoopbackOnly.socketFactory(loopback) === javax.net.SocketFactory.getDefault())
        assertFailsWith<IllegalArgumentException> { BrainSockets.LoopbackOnly.socketFactory(socket) }
    }

    @Test
    fun `a slot says why it stopped exactly while it is stopped`() {
        val id = LocalModelId("worker-4b")
        assertTrue(BrainSlotState(0, id, BrainPhase.BUSY).isLoaded)
        assertFalse(BrainSlotState(0, id, BrainPhase.STOPPED, BrainStopped(BrainStop.LOW_MEMORY)).isLoaded)
        assertFailsWith<IllegalArgumentException> { BrainSlotState(0, id, BrainPhase.STOPPED) }
        assertFailsWith<IllegalArgumentException> { BrainSlotState(0, id, BrainPhase.READY, BrainStopped(BrainStop.ASKED)) }
        assertEquals("The phone stopped the model because it was short of memory.", BrainStop.LOW_MEMORY.sentence)
    }

    // --- builds without the on-phone parts ---

    @Test
    fun `a build without the engine, the store or the team says so plainly`() = runTest {
        val said = "On-phone models are not available in this build."
        assertEquals(BrainReadiness.Unavailable(said), LocalBrainHost.Unavailable.readiness())
        val refused = assertFailsWith<BrainStartException> { LocalBrainHost.Unavailable.acquire(worker.toSpec()) }
        assertEquals(BrainStartFailure.UNAVAILABLE, refused.failure)
        assertEquals(said, refused.message)
        val probe = LocalBrainHost.Unavailable.probe(worker.toSpec())
        assertFalse(probe.works)
        assertEquals("Does not work: $said", probe.verdict)
        assertEquals(emptyList(), LocalBrainHost.Unavailable.slots.value)

        assertEquals(emptyList(), LocalModelStore.Unavailable.catalogue)
        assertEquals(emptyList(), LocalModelStore.Unavailable.installed())
        assertNull(LocalModelStore.Unavailable.find(worker.id))
        assertEquals(LocalModelStart.Refused(said), LocalModelStore.Unavailable.startDownload(worker.id))
        assertEquals(LocalModelStart.Refused(said), LocalModelStore.Unavailable.importFile("content://documents/1"))

        assertEquals(OnPhoneTeamState(), OnPhoneTeam.Unavailable.state.first())
        assertEquals(OwnerResult.Refused(said), OnPhoneTeam.Unavailable.use())
        assertEquals(OwnerResult.Refused(said), OnPhoneTeam.Unavailable.setRole(OnPhoneRole.WORKER, worker.id))
    }

    // --- the test report ---

    @Test
    fun `the report of a working model holds every number, raw and in words`() {
        val result = BrainProbeResult(
            spec = worker.toSpec(), at = 1_794_657_600_000, loaded = true, answered = true, usedTool = true, loadMillis = 2_540,
            reading = BrainSpeed(tokens = 1_210, millis = 10_000), writing = BrainSpeed(tokens = 64, millis = 8_000),
            processMemoryBytes = 3_543_348_019, freeMemoryBytes = 6_442_450_944, totalMemoryBytes = 16_106_127_360,
            processorFeatures = "system_info: n_threads = 6 | NEON = 1 | ARM_FMA = 1 | DOTPROD = 1", heat = PhoneHeat.WARM, threads = 6,
            channel = BrainChannel.SOCKET_FILE, engineLog = listOf("main: model loaded", "srv  update_slots: all slots are idle"),
        )
        assertTrue(result.works)
        assertEquals("Works.", result.verdict)
        assertEquals(121.0, result.reading!!.tokensPerSecond!!, 0.001)
        assertEquals(6.0, result.writing!!.wordsPerSecond!!, 0.001)
        val report = result.report(modelTitle = "Worker 4B", phone = "Example Phone, Android 16", app = "0.6.0-preview5")
        val expected = listOf(
            "On this phone: model test",
            "Model: Worker 4B, id worker-4b",
            "File: worker-4b.gguf",
            "Result: Works.",
            "Loaded: yes",
            "Time to load: 2.5 s",
            "Answered a short question: yes",
            "Made a tool call: yes",
            "Reading: about 90.8 words a second (1210 tokens in 10.0 s = 121.0 tokens a second)",
            "Writing: about 6.0 words a second (64 tokens in 8.0 s = 8.0 tokens a second)",
            "Memory used by the model's process: 3.30 GB (3,543,348,019 bytes)",
            "Free memory on the phone: 6.00 GB (6,442,450,944 bytes) of 15.00 GB (16,106,127,360 bytes)",
            "Phone heat: Warm",
            "Processor features: system_info: n_threads = 6 | NEON = 1 | ARM_FMA = 1 | DOTPROD = 1",
            "Engine settings: window 16384 tokens, answers up to 2048 tokens, threads 6, thinking budget engine default",
            "Channel: a socket file inside the app",
            "Safe mode (baseline processor code only): no",
            "Phone: Example Phone, Android 16",
            "App: 0.6.0-preview5",
            "Tested at (ms since 1970, UTC): 1794657600000",
            "Engine log (last 2 lines):",
            "  main: model loaded",
            "  srv  update_slots: all slots are idle",
        )
        assertEquals(expected, report.lines())
    }

    @Test
    fun `the report of a failed test says what failed and what was not measured`() {
        val stopped = BrainStopped(BrainStop.LOW_MEMORY, at = 5, detail = "REASON_LOW_MEMORY")
        val result = BrainProbeResult.notStarted(worker.toSpec(), BrainStartFailure.STOPPED_WHILE_LOADING, stopped)
        assertFalse(result.works)
        assertEquals("Does not work: The model stopped while it was loading.", result.verdict)
        val report = result.report()
        assertTrue("Model: id worker-4b" in report)
        assertTrue("Time to load: not measured" in report)
        assertTrue("Reading: not measured" in report)
        assertTrue("Memory used by the model's process: not measured" in report)
        assertTrue("Failed while: loading the model" in report)
        assertTrue("Start failure: STOPPED_WHILE_LOADING" in report)
        assertTrue("Engine stopped: LOW_MEMORY: REASON_LOW_MEMORY" in report)
        assertTrue("Phone: not measured" in report)
        assertTrue(report.endsWith("Engine log: none"))
        // A model that answers but makes no tool call does not "work": agents could only talk with it.
        val talksOnly = BrainProbeResult(worker.toSpec(), loaded = true, answered = true, usedTool = false)
        assertFalse(talksOnly.works)
        assertEquals("Answers, but cannot use tools: agents could only talk with it.", talksOnly.verdict)
        assertNull(BrainSpeed(0, 0).tokensPerSecond)
    }

    // --- the registry records ---

    @Test
    fun `an installed file's registry record states what the model can do and where its file is`() {
        val record = OnPhoneModels.descriptor(worker, now = 100)
        assertEquals(ModelId("mdl_phone_worker-4b"), record.id)
        assertEquals(ProviderId("prv_on_phone"), record.providerId)
        assertEquals("worker-4b", record.modelName)
        assertEquals("Worker 4B", record.displayName)
        assertEquals(ModelSource.IMPORTED_FILE, record.source)
        assertEquals("/data/brain/models/worker-4b.gguf", record.localPath)
        assertEquals(2_740_937_888, record.sizeBytes)
        assertEquals(ModelStatus.AVAILABLE, record.status)
        assertTrue(record.capabilities.toolCalling)
        assertEquals(13_107, record.capabilities.contextWindow)
        assertEquals(2_048, record.capabilities.maxOutputTokens)
        assertEquals(worker.id, OnPhoneModels.localId(record))
        assertTrue(OnPhoneModels.isOnPhoneId(record.id))
        assertFalse(OnPhoneModels.isOnPhoneId(ModelId("mdl_simulator")))
        assertFalse(OnPhoneModels.isOnPhoneId(null))

        // The owner's name, notes and switch survive a new record of the same file; the stated capabilities do not bend.
        val edited = record.copy(displayName = "My worker", notes = "fast", enabled = false, capabilities = record.capabilities.copy(contextWindow = 99_999))
        val again = OnPhoneModels.descriptor(worker, now = 200, existing = edited)
        assertEquals("My worker", again.displayName)
        assertEquals("fast", again.notes)
        assertFalse(again.enabled)
        assertEquals(100, again.createdAt)
        assertEquals(200, again.updatedAt)
        assertEquals(13_107, again.capabilities.contextWindow)

        // A deleted file's record is kept and marked.
        assertEquals(ModelStatus.UNAVAILABLE, OnPhoneModels.missing(record, now = 300).status)
        assertEquals(OnPhoneModels.missing(record, 300), OnPhoneModels.missing(OnPhoneModels.missing(record, 300), now = 400))

        // The provider's listing reports the same model.
        val listed = OnPhoneModels.remoteModel(worker)
        assertEquals(record.modelName, listed.name)
        assertEquals(record.capabilities, listed.capabilities)
    }

    @Test
    fun `the provider record is on this phone and only its models get the on-phone limits`() {
        val provider = OnPhoneModels.provider(now = 7)
        assertEquals(ProviderKind.ON_DEVICE, provider.kind)
        assertEquals("On this phone", provider.name)
        assertNull(provider.baseUrl)
        assertEquals(Locality.ON_DEVICE, provider.effectiveLocality)
        assertTrue(OnPhoneModels.isOnPhone(provider))
        val cloud = ModelProvider(ProviderId("prv_1"), "Cloud", ProviderKind.OPENAI_COMPATIBLE, locality = Locality.CLOUD, createdAt = 1, updatedAt = 1)
        assertFalse(OnPhoneModels.isOnPhone(cloud))
        assertFalse(OnPhoneModels.isOnPhone(null))
        val settings = FrameworkSettings(onPhoneTaskTimeoutMinutes = 90)
        assertEquals(90, OnPhoneModels.limitsFor(provider, settings)!!.taskTimeoutMinutes)
        assertNull(OnPhoneModels.limitsFor(cloud, settings))
    }

    @Test
    fun `a file the owner adds gets an id every side can use`() {
        assertEquals(LocalModelId("file-my-model.q4"), LocalModelId.forFile("My Model.Q4.gguf"))
        assertEquals(LocalModelId("file-model"), LocalModelId.forFile("???.gguf"))
        assertTrue(LocalModelId.forFile("/storage/Download/Ünïcödé  name (1).gguf").isWellFormed)
        assertTrue(LocalModelId.forFile("x".repeat(300) + ".gguf").isWellFormed)
        assertFalse(LocalModelId("Has Space").isWellFormed)
        assertFalse(LocalModelId("").isWellFormed)
    }

    @Test
    fun `a catalogue file is pinned by size and checksum and fetched over https, or over http from the owner's own machines`() {
        fun entry(url: String, sha256: String = "0f".repeat(32), sizeBytes: Long = 1_000) = LocalModelCatalogEntry(
            id = LocalModelId("tiny"), title = "Tiny", description = "A test file.", fileName = "tiny.gguf", sizeBytes = sizeBytes,
            sha256 = sha256, url = url, licenceName = "MIT",
        )
        assertEquals(LocalModelSettings(), entry("https://models.example/tiny.gguf").settings)
        // A test's own server: this machine, or the build machine as an emulator sees it.
        entry("http://127.0.0.1:8080/tiny.gguf")
        entry("http://10.0.2.2:8080/tiny.gguf")
        assertFailsWith<IllegalArgumentException> { entry("http://models.example/tiny.gguf") }
        assertFailsWith<IllegalArgumentException> { entry("ftp://127.0.0.1/tiny.gguf") }
        assertFailsWith<IllegalArgumentException> { entry("https://models.example/tiny.gguf", sha256 = "0F".repeat(32)) }
        assertFailsWith<IllegalArgumentException> { entry("https://models.example/tiny.gguf", sha256 = "abc") }
        assertFailsWith<IllegalArgumentException> { entry("https://models.example/tiny.gguf", sizeBytes = 0) }
    }

    @Test
    fun `a model of several files is pinned file by file, counted together and started from its first file`() {
        val more = LocalModelFile("big-00002-of-00002.gguf", 2_000, "1a".repeat(32), "https://models.example/big-00002-of-00002.gguf")
        val entry = LocalModelCatalogEntry(
            id = LocalModelId("big"), title = "Big", description = "Two files.", fileName = "big-00001-of-00002.gguf", sizeBytes = 1_000,
            sha256 = "0f".repeat(32), url = "https://models.example/big-00001-of-00002.gguf", licenceName = "MIT",
            settings = LocalModelSettings(residentBytes = 9_500_000_000), moreFiles = listOf(more),
        )
        assertEquals(listOf("big-00001-of-00002.gguf", "big-00002-of-00002.gguf"), entry.files.map { it.fileName })
        assertEquals(3_000, entry.totalBytes)
        // Every further file of a catalogue model has its checksum and a pinned address, and its own name.
        assertFailsWith<IllegalArgumentException> { entry.copy(moreFiles = listOf(more.copy(sha256 = null))) }
        assertFailsWith<IllegalArgumentException> { entry.copy(moreFiles = listOf(more.copy(url = "http://models.example/x.gguf"))) }
        assertFailsWith<IllegalArgumentException> { entry.copy(moreFiles = listOf(more.copy(fileName = entry.fileName))) }
        assertFailsWith<IllegalArgumentException> { LocalModelFile("../x.gguf", 1) }
        assertFailsWith<IllegalArgumentException> { LocalModelSettings(residentBytes = 0) }

        val installed = InstalledLocalModel(
            id = entry.id, title = entry.title, fileName = entry.fileName, path = "/data/models/big-00001-of-00002.gguf", sizeBytes = 1_000,
            settings = entry.settings, moreFiles = listOf(LocalModelFile(more.fileName, more.sizeBytes, more.sha256)),
        )
        assertEquals(listOf("/data/models/big-00001-of-00002.gguf", "/data/models/big-00002-of-00002.gguf"), installed.paths)
        assertEquals(3_000, installed.totalBytes)
        val spec = installed.toSpec()
        assertEquals("/data/models/big-00001-of-00002.gguf", spec.modelPath)
        assertEquals(9_500_000_000, spec.residentBytes)
        assertEquals(3_000, OnPhoneModels.descriptor(installed, now = 1).sizeBytes)
    }

    // --- the on-phone settings ---

    @Test
    fun `the on-phone limits have the owner's defaults and stay inside what the settings screen accepts`() {
        assertEquals(OnPhoneLimits(taskTimeoutMinutes = 60, objectiveTimeoutMinutes = 480, maxPlanTasks = 5, maxRevisionRounds = 1, oneTaskAtATime = true), FrameworkSettings().onPhoneLimits)
        val wild = FrameworkSettings(onPhoneTaskTimeoutMinutes = 0, onPhoneObjectiveTimeoutMinutes = 1_000_000, onPhoneMaxPlanTasks = -3, onPhoneMaxRevisionRounds = 99, onPhoneOneTaskAtATime = false)
        assertEquals(OnPhoneLimits(10, 2_880, 1, 3, oneTaskAtATime = false), wild.onPhoneLimits)
        // The general limits are untouched by them.
        assertEquals(15, FrameworkSettings().taskTimeoutMinutes)
        assertEquals(90, FrameworkSettings().objectiveTimeoutMinutes)
    }

    @Test
    fun `the on-phone settings are stored with the settings and are not in the backup file`() {
        val json = Json { encodeDefaults = true }
        val team = OnPhoneTeamState(
            worker = worker.id, checker = checker.id, inUse = true,
            before = listOf(OnPhoneAgentBefore(AgentId("agt_1"), ModelId("mdl_1"), listOf(ModelId("mdl_2"))), OnPhoneAgentBefore(AgentId("agt_2"))),
        )
        val settings = FrameworkSettings(onPhoneMaxPlanTasks = 3).withOnPhoneTeam(team)
        assertEquals(team, settings.onPhoneTeam)
        assertEquals(worker.id, settings.onPhoneWorker)
        assertEquals(3, settings.onPhoneMaxPlanTasks, "writing the team touches nothing else")
        val text = json.encodeToString(FrameworkSettings.serializer(), settings)
        assertEquals(settings, json.decodeFromString(FrameworkSettings.serializer(), text))
        // Settings stored before these fields existed read as the defaults.
        assertEquals(OnPhoneTeamState(), json.decodeFromString(FrameworkSettings.serializer(), "{}").onPhoneTeam)
        assertEquals(FrameworkSettings(), settings.withOnPhoneTeam(OnPhoneTeamState()).copy(onPhoneMaxPlanTasks = 5))
        // The backup's settings are an allow-list: none of the on-phone fields is among them.
        val inBackup = json.encodeToJsonElement(BackupSettings.serializer(), BackupSettings.of(settings)).jsonObject.keys
        assertEquals(BackupSettings.KEYS.toSet(), inBackup)
        assertTrue(inBackup.none { it.startsWith("onPhone") })
    }

    // --- the on-phone team's rules ---

    private val installed = setOf(worker.id, checker.id)
    private val workerModel = "mdl_phone_worker-4b"
    private val checkerModel = "mdl_phone_checker-e4b"
    private val team = listOf(
        agent("agt_director", AgentKind.DIRECTOR, "mdl_cloud", fallbacks = listOf("mdl_cheap")),
        agent("agt_writer", AgentKind.SPECIALIST, "mdl_cloud"),
        agent("agt_reviewer", AgentKind.REVIEWER, "mdl_other"),
        agent("agt_operator", AgentKind.OPERATOR),
    )

    private fun <T> OwnerResult<T>.done(): T = when (this) {
        is OwnerResult.Done -> value
        is OwnerResult.Refused -> throw AssertionError("refused: $reason")
    }

    private fun applied(agents: List<AgentProfile>, plan: OnPhoneTeamPlan): List<AgentProfile> {
        val changes = plan.assignments.associateBy { it.agentId }
        return agents.map { a -> changes[a.id]?.let { a.copy(modelId = it.modelId, fallbackModelIds = it.fallbackModelIds) } ?: a }
    }

    @Test
    fun `choosing a role needs the file on the phone`() {
        val chosen = OnPhoneTeamRules.setRole(OnPhoneTeamState(), OnPhoneRole.WORKER, worker.id, installed).done()
        assertEquals(OnPhoneTeamState(worker = worker.id), chosen)
        assertEquals(setOf(OnPhoneRole.WORKER), chosen.rolesOf(worker.id))
        assertEquals(OwnerResult.Refused("That model's file is not on this phone."), OnPhoneTeamRules.setRole(chosen, OnPhoneRole.CHECKER, checker.id, setOf(worker.id)))
        assertEquals(chosen.copy(worker = null), OnPhoneTeamRules.setRole(chosen, OnPhoneRole.WORKER, null, installed).done())
        // A team in use keeps a worker.
        assertIs<OwnerResult.Refused>(OnPhoneTeamRules.setRole(chosen.copy(inUse = true), OnPhoneRole.WORKER, null, installed))
        // A deleted file loses its role.
        assertEquals(OnPhoneTeamState(worker = worker.id), OnPhoneTeamRules.afterInstalledChanged(OnPhoneTeamState(worker.id, checker.id), setOf(worker.id)))
    }

    @Test
    fun `using the team gives the worker to everyone but the Reviewer and sets fallback models aside`() {
        assertEquals(OwnerResult.Refused(OnPhoneTeamRules.NO_WORKER), OnPhoneTeamRules.use(OnPhoneTeamState(), team, installed))
        assertEquals(OwnerResult.Refused(OnPhoneTeamRules.WORKER_FILE_MISSING), OnPhoneTeamRules.use(OnPhoneTeamState(worker = worker.id), team, emptySet()))

        val plan = OnPhoneTeamRules.use(OnPhoneTeamState(worker.id, checker.id), team, installed).done()
        val after = applied(team, plan)
        assertEquals(listOf(workerModel, workerModel, checkerModel, workerModel), after.map { it.modelId?.value })
        assertTrue(after.all { it.fallbackModelIds.isEmpty() }, "nothing moves to another model by itself")
        assertFalse(plan.checkerIsWorker)
        assertTrue(plan.state.inUse)
        assertEquals(
            listOf(
                OnPhoneAgentBefore(AgentId("agt_director"), ModelId("mdl_cloud"), listOf(ModelId("mdl_cheap"))),
                OnPhoneAgentBefore(AgentId("agt_writer"), ModelId("mdl_cloud")),
                OnPhoneAgentBefore(AgentId("agt_reviewer"), ModelId("mdl_other")),
                OnPhoneAgentBefore(AgentId("agt_operator")),
            ),
            plan.state.before,
        )
        assertEquals(OnPhoneTeamChange(plan.state, agentsChanged = 4), plan.toChange())

        // Again, with an agent added since and another worker: the newcomer is taken over, the roles re-applied, and what
        // is stored for going back stays what the agents had before the team.
        val grown = after + agent("agt_new", AgentKind.SPECIALIST, "mdl_cloud")
        val swapped = OnPhoneTeamRules.setRole(plan.state, OnPhoneRole.WORKER, checker.id, installed).done()
        val second = OnPhoneTeamRules.use(swapped, grown, installed).done()
        assertEquals(listOf(checkerModel, checkerModel, checkerModel, checkerModel, checkerModel), applied(grown, second).map { it.modelId?.value })
        assertEquals(4, second.assignments.size, "the Reviewer already had it")
        assertTrue(second.checkerIsWorker)
        assertEquals(plan.state.before + OnPhoneAgentBefore(AgentId("agt_new"), ModelId("mdl_cloud")), second.state.before)

        // Without a checker the Reviewer gets the worker, and the answer says so.
        val alone = OnPhoneTeamRules.use(OnPhoneTeamState(worker = worker.id), team, setOf(worker.id)).done()
        assertTrue(alone.checkerIsWorker)
        assertEquals(setOf(workerModel), applied(team, alone).map { it.modelId?.value }.toSet())
    }

    @Test
    fun `going back returns what each agent had, except where the owner chose since or the model is gone`() {
        assertEquals(OwnerResult.Refused(OnPhoneTeamRules.NOT_IN_USE), OnPhoneTeamRules.goBack(OnPhoneTeamState(worker.id), team, emptySet()))
        val used = OnPhoneTeamRules.use(OnPhoneTeamState(worker.id, checker.id), team, installed).done()
        val onPhone = applied(team, used)

        val registered = setOf("mdl_cloud", "mdl_cheap", "mdl_other", workerModel, checkerModel).map(::ModelId).toSet()
        val back = OnPhoneTeamRules.goBack(used.state, onPhone, registered).done()
        assertEquals(team, applied(onPhone, back), "everything is as it was")
        assertEquals(OnPhoneTeamState(worker.id, checker.id), back.state)
        assertEquals(emptyList(), back.leftAlone)
        assertEquals(4, back.assignments.size, "every agent the team took over is changed back, the one that had no model too")

        // The owner gave the Writer another model since; the Reviewer's earlier model was removed; the Director is gone.
        val later = onPhone.filter { it.id != AgentId("agt_director") }
            .map { if (it.id == AgentId("agt_writer")) it.copy(modelId = ModelId("mdl_mine")) else it }
        val partly = OnPhoneTeamRules.goBack(used.state, later, registered - ModelId("mdl_other")).done()
        val result = applied(later, partly).associate { it.id.value to it.modelId?.value }
        assertEquals(mapOf("agt_writer" to "mdl_mine", "agt_reviewer" to null, "agt_operator" to null), result)
        assertEquals(
            listOf("Writer keeps the model you gave it since.", "Reviewer has no model now: the one it used before no longer exists."),
            partly.leftAlone,
        )
        assertFalse(partly.state.inUse)
        assertEquals(emptyList(), partly.state.before)
    }
}
