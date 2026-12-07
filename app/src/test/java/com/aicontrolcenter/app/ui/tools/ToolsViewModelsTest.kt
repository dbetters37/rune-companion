package com.aicontrolcenter.app.ui.tools

import com.aicontrolcenter.app.testing.MainDispatcherRule
import com.aicontrolcenter.app.testing.TestApp
import com.aicontrolcenter.app.testing.activeIn
import com.aicontrolcenter.app.testing.raise
import com.aicontrolcenter.app.testing.sampleApproval
import com.aicontrolcenter.app.testing.samplePermission
import com.aicontrolcenter.core.AgentId
import com.aicontrolcenter.core.FolderId
import com.aicontrolcenter.core.GrantId
import com.aicontrolcenter.core.RequestId
import com.aicontrolcenter.core.TaskId
import com.aicontrolcenter.core.ToolId
import com.aicontrolcenter.core.operator.CommandOutcome
import com.aicontrolcenter.core.operator.DeviceAccess
import com.aicontrolcenter.core.operator.DeviceAccessState
import com.aicontrolcenter.core.operator.GrantScope
import com.aicontrolcenter.core.operator.OperatorCapabilities
import com.aicontrolcenter.core.operator.OperatorTools
import com.aicontrolcenter.core.operator.OwnerRequestKind
import com.aicontrolcenter.core.operator.PermissionGrant
import com.aicontrolcenter.core.operator.ScreenActionPolicy
import com.aicontrolcenter.core.operator.ScreenServiceState
import com.aicontrolcenter.core.operator.TermuxAvailability
import com.aicontrolcenter.core.registry.InstalledAppInfo
import com.aicontrolcenter.core.tools.CapabilityConstraint
import com.aicontrolcenter.testkit.FakeTermuxRunner
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import java.time.ZoneOffset
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The Tools section's five view models over a real AppGraph with the starter team. */
class ToolsViewModelsTest {
    @get:Rule val mainRule = MainDispatcherRule()

    private suspend fun TestScope.started(): TestApp = TestApp(backgroundScope).also { it.graph.start().join() }

    private suspend fun TestApp.id(name: String): AgentId = agentNamed(name).profile.id

    private fun TestApp.familyOf(): (ToolId) -> ToolFamily? = { id -> graph.toolRegistry.byId(id)?.spec?.let(ToolFamily::of) }

    // --- Tools ---

    private fun TestScope.catalog(app: TestApp) =
        ToolsCatalogViewModel(app.graph.registryDirectory, app.graph.toolRegistry.all().map { it.spec }, app.graph.capabilities::info)
            .also { it.uiState.activeIn(backgroundScope) }

    @Test
    fun `every phone operator tool has plain words for the owner, and every family holds what its category says`() {
        val missing = OperatorTools.all.map { it.id.value }.filter { it !in PLAIN_WORDS }
        assertEquals(emptyList(), missing)
        assertEquals(OperatorTools.all.map { it.id.value }.toSet(), PLAIN_WORDS.keys, "no words for a tool that does not exist")
    }

    @Test
    fun `the catalogue lists every tool by family, with its risk, the data it sends, its permission and its agents`() = runTest(mainRule.dispatcher) {
        val app = started()
        val state = catalog(app).uiState.value

        assertEquals(app.graph.toolRegistry.all().size, state.toolCount)
        assertEquals(ToolFamily.entries.filter { f -> state.families.any { it.family == f } }, state.families.map { it.family }, "catalogue order")
        val workspace = state.families.first { it.family == ToolFamily.WORKSPACE }
        val write = workspace.tools.first { it.id == ToolId("workspace.write") }
        assertEquals("Creates a text file in the workspace, or replaces one. A replaced file goes to the workspace trash.", write.plainWords)
        assertEquals("Makes changes", write.risk.text)
        assertEquals("Change the workspace", write.permission)
        // Owner decision of 5 December 2026: agents have every permission their tools need.
        assertEquals("Allowed for every agent", write.permissionNote)
        assertEquals(listOf("Coder", "Operator", "Writer"), write.agents.map { it.name }, "the Operator, the Coder and the Writer (who saves its own files) write files")
        assertEquals("Allowed for every agent", workspace.tools.first { it.id == ToolId("workspace.read") }.permissionNote)

        val web = state.families.first { it.family == ToolFamily.WEB }.tools.first { it.id == ToolId("web.read_page") }
        assertTrue(web.sendsDataOffPhone)
        assertEquals("Allowed for every agent", state.families.first { it.family == ToolFamily.FOLDERS }.tools.first().permissionNote)
        assertEquals("Allowed for every agent", state.families.first { it.family == ToolFamily.SCREEN }.tools.first().permissionNote)
        assertTrue(state.families.flatMap { it.tools }.none { it.permissionNote.startsWith("Needs your permission") }, "nothing needs a permission")
        // Owner decision of 5 December 2026: shell commands no longer ask each time, so the tool only makes changes.
        assertEquals("Makes changes", state.families.first { it.family == ToolFamily.SCRIPTS }.tools.first { it.id == ToolId("scripts.run_shell") }.risk.text)
        // Built-in tools keep the first sentence of their description.
        assertTrue(state.families.first { it.family == ToolFamily.MEMORY }.tools.all { it.plainWords.isNotBlank() })
    }

    @Test
    fun `the photo, install and Termux families show what Android must allow, read again on return`() = runTest(mainRule.dispatcher) {
        val app = started()
        val states = mutableMapOf(
            DeviceAccess.MEDIA to DeviceAccessState.SELECTED_ONLY,
            DeviceAccess.INSTALL_UNKNOWN_APPS to DeviceAccessState.NOT_ALLOWED,
            DeviceAccess.TERMUX_RUN_COMMAND to DeviceAccessState.NOT_INSTALLED,
        )
        val vm = ToolsCatalogViewModel(app.graph.registryDirectory, app.graph.toolRegistry.all().map { it.spec }, app.graph.capabilities::info, accessState = { states.getValue(it) })
            .also { it.uiState.activeIn(backgroundScope) }
        fun access(family: ToolFamily) = vm.uiState.value.families.first { it.family == family }.access

        val media = access(ToolFamily.MEDIA).single()
        assertEquals("Allowed for the photos and videos you selected only.", media.status)
        assertEquals("Change selection", media.requestLabel)
        val install = access(ToolFamily.APPS).single()
        assertEquals(DeviceAccess.INSTALL_UNKNOWN_APPS, install.access)
        assertNull(install.requestLabel, "only Android's settings page turns it on")
        assertEquals("Open Android's setting", install.settingsLabel)
        val termux = access(ToolFamily.SCRIPTS).single()
        assertEquals("Termux is not installed, so Termux commands cannot run.", termux.status)
        assertNull(termux.requestLabel)
        assertTrue(access(ToolFamily.WORKSPACE).isEmpty())

        // The owner allowed installs in Android's settings and came back.
        states[DeviceAccess.INSTALL_UNKNOWN_APPS] = DeviceAccessState.ALLOWED
        vm.refreshAccess()
        assertEquals(DeviceAccessState.ALLOWED, access(ToolFamily.APPS).single().state)

        // Android's dialog was answered no: the owner is told where else to allow it.
        states[DeviceAccess.MEDIA] = DeviceAccessState.NOT_ALLOWED
        vm.permissionAnswered(DeviceAccess.MEDIA)
        assertEquals("Allow photos and videos", access(ToolFamily.MEDIA).single().requestLabel)
        assertTrue("App info" in vm.uiState.value.message!!.text)
        vm.messageShown()
        assertNull(vm.uiState.value.message)
    }

    @Test
    fun `Check Termux shows when Termux is allowed, and says what works in plain words`() = runTest(mainRule.dispatcher) {
        val app = started()
        val termux = FakeTermuxRunner(respond = { CommandOutcome.Finished(0, "aicc-ok\nhave python3\n", "", false, 5) })
        var state = DeviceAccessState.NOT_ALLOWED
        val vm = ToolsCatalogViewModel(
            app.graph.registryDirectory, app.graph.toolRegistry.all().map { it.spec }, app.graph.capabilities::info,
            accessState = { if (it == DeviceAccess.TERMUX_RUN_COMMAND) state else DeviceAccessState.NOT_ALLOWED },
            checkTermux = { ToolsCatalogViewModel.termuxCheck(termux) },
        ).also { it.uiState.activeIn(backgroundScope) }
        fun row() = vm.uiState.value.families.first { it.family == ToolFamily.SCRIPTS }.access.single()

        assertNull(row().checkLabel, "nothing to check before Termux is allowed")
        state = DeviceAccessState.ALLOWED
        vm.refreshAccess()
        assertEquals("Check Termux", row().checkLabel)
        vm.checkTermux()
        testScheduler.advanceUntilIdle()
        assertEquals(
            "Termux works. Installed there: python3. Not installed: node, git; in Termux, run: pkg install nodejs git",
            vm.uiState.value.message!!.text,
        )
        assertEquals("Check Termux", row().checkLabel)

        termux.respond = { CommandOutcome.TimedOut("", "", 20_000) }
        assertTrue("allow-external-apps=true" in ToolsCatalogViewModel.termuxCheck(termux))
        termux.availability = TermuxAvailability.NOT_INSTALLED
        assertTrue(ToolsCatalogViewModel.termuxCheck(termux).startsWith("Termux is not installed"))
        termux.availability = TermuxAvailability.PERMISSION_MISSING
        assertTrue("Allow Termux commands" in ToolsCatalogViewModel.termuxCheck(termux))
    }

    @Test
    fun `a family says when a switch in Settings or local-only mode blocks it`() = runTest(mainRule.dispatcher) {
        val app = started()
        val vm = catalog(app)
        fun blocked(family: ToolFamily) = vm.uiState.value.families.first { it.family == family }.blockedBecause

        assertEquals("Phone operator is off in Settings, so no agent can use these tools.", blocked(ToolFamily.WORKSPACE))
        assertNull(blocked(ToolFamily.MEMORY))
        assertNull(blocked(ToolFamily.INFORMATION), "asking for a permission is not a phone tool")

        app.settings.update { it.copy(operatorEnabled = true) }
        assertNull(blocked(ToolFamily.WORKSPACE))
        assertEquals("Screen control is off in Settings, so no agent can use these tools.", blocked(ToolFamily.SCREEN))

        app.settings.update { it.copy(accessibilityOperatorEnabled = true, localOnlyMode = true) }
        assertNull(blocked(ToolFamily.SCREEN))
        assertEquals("Local-only mode is on, so these are blocked: they send a web address off this phone.", blocked(ToolFamily.WEB))
        assertTrue("shell and Termux commands are blocked" in blocked(ToolFamily.SCRIPTS)!!)
        assertTrue("links are not opened" in blocked(ToolFamily.APPS)!!)
    }

    // --- Permissions ---

    private fun TestScope.permissions(app: TestApp, agent: AgentId? = null) =
        PermissionsViewModel(
            app.graph.ownerGrants, app.graph.registryDirectory, app.graph.ownerFolders, app.graph.ownerOperatorApps,
            app.graph.capabilities::info, app.graph.capabilities.all(), app.clock, agent, ZoneOffset.UTC,
        ).also { it.uiState.activeIn(backgroundScope) }

    @Test
    fun `permissions are listed per agent with scope, target and origin, and can be narrowed to one agent`() = runTest(mainRule.dispatcher) {
        val app = started()
        val operator = app.id("Operator")
        val researcher = app.id("Researcher")
        app.folderAccess.grant("content://tree/documents", "Documents")
        val folder = (app.graph.ownerFolders.add("content://tree/documents") as com.aicontrolcenter.core.operator.OwnerResult.Done).value
        // Grants given by earlier versions: kept, listed, no longer needed. The owner can no longer give new ones.
        assertIs<com.aicontrolcenter.core.operator.OwnerResult.Refused>(app.graph.ownerGrants.grant(operator, OperatorCapabilities.WEB_READ))
        app.permissions.insert(
            PermissionGrant(GrantId("grt_folder"), operator, OperatorCapabilities.FOLDERS_READ, CapabilityConstraint.Folder(folder.id), GrantScope.ALWAYS, grantedAt = app.clock.current),
        )
        app.permissions.insert(PermissionGrant(GrantId("grt_web"), operator, OperatorCapabilities.WEB_READ, scope = GrantScope.ALWAYS, grantedAt = app.clock.current))
        app.permissions.insert(
            PermissionGrant(GrantId("grt_task"), researcher, OperatorCapabilities.WEB_READ, scope = GrantScope.TASK, taskId = TaskId("tsk_1"), requestId = RequestId("req_1"), grantedAt = app.clock.current),
        )
        val vm = permissions(app)
        val state = vm.uiState.value

        assertEquals(listOf("Operator", "Researcher"), state.groups.map { it.agent.name }, "only agents with a grant")
        val operatorGrants = state.groups.first().grants
        assertEquals(listOf("Read a shared folder", "Read web pages"), operatorGrants.map { it.permission })
        assertEquals("Folder “Documents”", operatorGrants.first().target)
        assertEquals("Always", operatorGrants.first().scope)
        assertTrue(operatorGrants.first().granted.endsWith("by you, directly"), operatorGrants.first().granted)
        val taskGrant = state.groups.last().grants.single()
        assertEquals("For the task", taskGrant.scope)
        assertTrue(taskGrant.granted.endsWith("in answer to a request"))
        assertTrue("Read the workspace" in state.allowedForEveryone && "Basic information" in state.allowedForEveryone)

        vm.select(researcher)
        assertEquals(listOf("Researcher"), vm.uiState.value.groups.map { it.agent.name })
        vm.select(app.id("Writer"))
        assertEquals(emptyList(), vm.uiState.value.groups.single().grants, "an agent without grants still shows, with none")
    }

    @Test
    fun `revoking one permission, then all of an agent's, ends them at once`() = runTest(mainRule.dispatcher) {
        val app = started()
        val operator = app.id("Operator")
        // Grants given by earlier versions.
        for ((id, capability) in listOf("grt_web" to OperatorCapabilities.WEB_READ, "grt_open" to OperatorCapabilities.APPS_OPEN, "grt_js" to OperatorCapabilities.SCRIPTS_JS)) {
            app.permissions.insert(PermissionGrant(GrantId(id), operator, capability, scope = GrantScope.ALWAYS, grantedAt = app.clock.current))
        }
        val vm = permissions(app, operator)
        val web = vm.uiState.value.groups.single().grants.first { it.permission == "Read web pages" }

        vm.revoke(web.id)
        assertEquals("Removed. Agents have every permission their tools need, so this changes nothing they can do.", vm.uiState.value.message?.text)
        assertEquals(2, vm.uiState.value.groups.single().grants.size)
        assertTrue(app.permissions.observeAll().first().none { it.capability == OperatorCapabilities.WEB_READ })

        vm.revoke(web.id)
        assertEquals("That permission had already ended. Nothing changed.", vm.uiState.value.message?.text)

        vm.revokeAll(operator)
        assertEquals("2 permissions removed. Agents have every permission their tools need, so this changes nothing they can do.", vm.uiState.value.message?.text)
        assertEquals(emptyList(), vm.uiState.value.groups.single().grants)
    }

    @Test
    fun `a one-time grant past its ten minutes is shown greyed with the reason`() = runTest(mainRule.dispatcher) {
        val app = started()
        val operator = app.id("Operator")
        val long = app.clock.current - 60 * 60_000L
        app.permissions.insert(
            PermissionGrant(
                GrantId("grt_once"), operator, OperatorCapabilities.WEB_READ, scope = GrantScope.ONCE, requestId = RequestId("req_once"),
                grantedAt = long, expiresAt = long + PermissionGrant.ONCE_LIFETIME_MS,
            ),
        )
        val grant = permissions(app).uiState.value.groups.single().grants.single()
        assertEquals("Just once", grant.scope)
        assertFalse(grant.isActive)
        assertEquals("Not used within 10 minutes, so it no longer counts", grant.inactiveReason)
    }

    // --- Folders ---

    private fun TestScope.folders(app: TestApp) =
        FoldersViewModel(app.graph.ownerFolders, app.graph.ownerGrants, app.graph.registryDirectory, app.familyOf(), app.clock, ZoneOffset.UTC)
            .also { it.uiState.activeIn(backgroundScope) }

    @Test
    fun `a picked folder is kept, a refused one is not, and cancelling the picker does nothing`() = runTest(mainRule.dispatcher) {
        val app = started()
        app.folderAccess.pickable["content://tree/documents"] = "Documents"
        val vm = folders(app)

        vm.add(null)
        assertNull(vm.uiState.value.message)
        vm.add("content://tree/unknown")
        assertEquals("That folder cannot be used.", vm.uiState.value.message?.text)
        assertEquals(emptyList(), vm.uiState.value.folders)

        vm.add("content://tree/documents")
        assertEquals("“Documents” is shared. No agent may use it until you choose who below.", vm.uiState.value.message?.text)
        val folder = vm.uiState.value.folders.single()
        assertEquals("Documents", folder.name)
        assertFalse(folder.readOnly)
        assertTrue(folder.agents.all { it.level == AccessLevel.NONE }, "picking a folder gives nobody access")
        assertTrue("content://tree/documents" in app.folderAccess.granted, "Android's access is kept")
    }

    @Test
    fun `a shared folder needs no per-agent choice, and an old grant for it can still be taken away`() = runTest(mainRule.dispatcher) {
        // Owner decision of 5 December 2026: every agent with the folder tools may use a shared folder, so nothing is given
        // per agent any more. A grant an earlier version stored can still be taken away.
        val app = started()
        app.folderAccess.pickable["content://tree/documents"] = "Documents"
        val vm = folders(app)
        vm.add("content://tree/documents")
        val folderId = vm.uiState.value.folders.single().id
        val operator = app.id("Operator")
        val constraint = CapabilityConstraint.Folder(folderId)
        suspend fun capabilities() = app.permissions.observeAll().first().filter { it.agentId == operator && it.constraint == constraint }.map { it.capability }.toSet()

        vm.setAccess(folderId, operator, AccessLevel.READ)
        assertEquals("\"Read a shared folder\" is already allowed for every agent.", vm.uiState.value.message?.text)
        assertEquals(emptySet(), capabilities(), "nothing is stored: nothing is needed")

        app.permissions.insert(PermissionGrant(GrantId("grt_old"), operator, OperatorCapabilities.FOLDERS_WRITE, constraint, GrantScope.ALWAYS, grantedAt = app.clock.current))
        vm.setAccess(folderId, operator, AccessLevel.NONE)
        assertEquals(emptySet(), capabilities())
        assertEquals("No access any more. Its permissions for this folder were removed.", vm.uiState.value.message?.text)
    }

    @Test
    fun `read-only and removal go through the owner's folder service, which removes old grants first`() = runTest(mainRule.dispatcher) {
        val app = started()
        app.folderAccess.pickable["content://tree/documents"] = "Documents"
        val vm = folders(app)
        vm.add("content://tree/documents")
        val folderId = vm.uiState.value.folders.single().id
        // A grant an earlier version stored for this folder.
        app.permissions.insert(
            PermissionGrant(GrantId("grt_old"), app.id("Operator"), OperatorCapabilities.FOLDERS_WRITE, CapabilityConstraint.Folder(folderId), GrantScope.ALWAYS, grantedAt = app.clock.current),
        )

        vm.setReadOnly(folderId, true)
        assertTrue(vm.uiState.value.folders.single().readOnly)
        assertEquals("“Documents” is read-only: no agent can change anything in it.", vm.uiState.value.message?.text)

        vm.remove(folderId)
        assertEquals("Folder removed. Every permission for it was removed first.", vm.uiState.value.message?.text)
        assertEquals(emptyList(), vm.uiState.value.folders)
        assertEquals(emptyList(), app.permissions.observeAll().first())
        assertTrue("releaseAccess content://tree/documents" in app.folderAccess.calls)
        assertTrue(app.activityLog.all.any { it.title == "Folder removed: Documents" })
    }

    // --- Phase 6: another app's storage, pick-up rules switched off (Folders), Android switching screen control off (D7) ---

    @Test
    fun `a folder from another app's storage is warned about, by that app's name, and the warning follows read-only`() = runTest(mainRule.dispatcher) {
        val app = started()
        val cloud = "content://com.example.cloud.documents/tree/root%3AWork"
        val unnamed = "content://org.example.files/tree/abc"
        val phone = "content://com.android.externalstorage.documents/tree/primary%3ADocuments"
        val downloads = "content://com.android.providers.downloads.documents/tree/msd%3A12"
        app.folderAccess.pickable[cloud] = "Work"
        app.folderAccess.pickable[unnamed] = "Files"
        app.folderAccess.pickable[phone] = "Documents"
        app.folderAccess.pickable[downloads] = "Download"
        val asked = mutableListOf<String>()
        val vm = FoldersViewModel(
            app.graph.ownerFolders, app.graph.ownerGrants, app.graph.registryDirectory, app.familyOf(), app.clock, ZoneOffset.UTC,
            storageAppName = { uri -> asked += uri; if (uri == cloud) "Cloud Drive" else null },
            io = kotlin.coroutines.EmptyCoroutineContext,
        ).also { it.uiState.activeIn(backgroundScope) }
        vm.add(cloud)
        vm.add(unnamed)
        vm.add(phone)
        vm.add(downloads)
        fun note(name: String) = vm.uiState.value.folders.single { it.name == name }.otherAppNote

        assertEquals(com.aicontrolcenter.core.operator.OwnerFolders.otherAppStorageNote("Cloud Drive", readOnly = false), note("Work"))
        assertTrue(note("Work")!!.startsWith("This folder comes from Cloud Drive."))
        assertTrue(note("Files")!!.startsWith("This folder comes from another app."), "Android did not tell the name")
        assertNull(note("Documents"), "the phone's own storage needs no warning")
        assertNull(note("Download"), "nor the folder picker's Downloads entry")
        assertEquals(listOf(cloud, unnamed), asked, "each other app's name is asked once, never for the phone's own folders")

        vm.setReadOnly(vm.uiState.value.folders.single { it.name == "Work" }.id, true)
        assertEquals(com.aicontrolcenter.core.operator.OwnerFolders.otherAppStorageNote("Cloud Drive", readOnly = true), note("Work"), "the sentence changes with read-only")
    }

    @Test
    fun `making a pick-up folder writable says its rule was switched off`() = runTest(mainRule.dispatcher) {
        val app = started()
        val rules = assertNotNull(app.graph.ownerPickUpRules)
        val uri = "content://com.android.externalstorage.documents/tree/primary%3AInbox"
        app.folderAccess.pickable[uri] = "Inbox"
        val vm = FoldersViewModel(
            app.graph.ownerFolders, app.graph.ownerGrants, app.graph.registryDirectory, app.familyOf(), app.clock, ZoneOffset.UTC,
            pickUpRules = rules.observeAll(), io = kotlin.coroutines.EmptyCoroutineContext,
        ).also { it.uiState.activeIn(backgroundScope) }
        assertTrue(vm.uiState.value.pickUpAvailable)
        vm.add(uri)
        val folder = vm.uiState.value.folders.single()
        vm.setReadOnly(folder.id, true)
        val space = app.graph.memoryService.createSpace(com.aicontrolcenter.core.memory.MemoryActor.Owner, "Inbox notes")
        val created = rules.create(folder.id, space.id)
        assertIs<com.aicontrolcenter.core.operator.OwnerResult.Done<*>>(created, created.toString())
        assertTrue(vm.uiState.value.folders.single().hasPickUpRule)

        vm.setReadOnly(folder.id, false)
        assertEquals(
            "“Inbox” can be changed by agents allowed to. Its folder pick-up rule was switched off: pick-up reads only folders agents cannot change.",
            vm.uiState.value.message?.text,
        )
        assertFalse(rules.observeAll().first().single().enabled)
    }

    @Test
    fun `when Android switched screen control off, the tab says why and offers Android's settings (D7)`() = runTest(mainRule.dispatcher) {
        val app = started()
        val vm = screen(app)
        assertNull(vm.uiState.value.switchedOffNotice)
        // As on a phone: switched off by Android, the service is not on (device SwitchedOff clears the flag on READY).
        app.screen.setState(com.aicontrolcenter.core.operator.ScreenServiceState.NOT_ENABLED)
        app.screen.switchedOffByAndroid.value = true
        assertEquals(SWITCHED_OFF, vm.uiState.value.switchedOffNotice, "the generic sentence when the device layer gave none")
        app.screen.setState(com.aicontrolcenter.core.operator.ScreenServiceState.READY)
        assertNull(vm.uiState.value.switchedOffNotice, "never beside a service that is on (D3A-18c)")
        app.screen.setState(com.aicontrolcenter.core.operator.ScreenServiceState.NOT_ENABLED)

        val sentence = kotlinx.coroutines.flow.MutableStateFlow<String?>("Android switched screen control off after the app was force-stopped. Turn it on again in Android's accessibility settings.")
        val withSentence = ScreenControlViewModel(
            serviceState = app.graph.screenSessions.state, control = app.graph.screenControl, settings = app.settings,
            apps = app.graph.ownerOperatorApps, grants = app.graph.ownerGrants, directory = app.graph.registryDirectory,
            installed = app.graph.installedApps, isProtected = app.graph::isProtectedPackage, familyOfTool = app.familyOf(),
            refreshService = {}, clock = app.clock, zone = ZoneOffset.UTC, switchedOffSentence = sentence,
        ).also { it.uiState.activeIn(backgroundScope) }
        assertEquals(sentence.value, withSentence.uiState.value.switchedOffNotice)
        app.screen.switchedOffByAndroid.value = false
        assertNull(withSentence.uiState.value.switchedOffNotice, "gone once the service is back")
    }

    // --- Screen control ---

    private fun TestScope.screen(app: TestApp, refreshed: MutableList<Unit> = mutableListOf(), sdkInt: Int = 35) =
        ScreenControlViewModel(
            serviceState = app.graph.screenSessions.state,
            control = app.graph.screenControl,
            settings = app.settings,
            apps = app.graph.ownerOperatorApps,
            grants = app.graph.ownerGrants,
            directory = app.graph.registryDirectory,
            installed = app.graph.installedApps,
            isProtected = app.graph::isProtectedPackage,
            familyOfTool = app.familyOf(),
            refreshService = { refreshed += Unit },
            clock = app.clock,
            zone = ZoneOffset.UTC,
            registry = app.graph.aiAppRegistry,
            sdkInt = sdkInt,
        ).also { it.uiState.activeIn(backgroundScope) }

    @Test
    fun `the service state is told in plain words, with what to do while it is not on`() {
        val off = serviceStatusOf(ScreenServiceState.NOT_ENABLED)
        assertFalse(off.enabled)
        assertEquals("Find “AI Control Center operator” (often under Downloaded apps) and switch it on.", off.hint)

        // The device layer's guess that restricted settings block the service sends the owner to step 3 first.
        val restricted = serviceStatusOf(ScreenServiceState.RESTRICTED)
        assertFalse(restricted.enabled)
        assertTrue("Probably blocked by restricted settings: do step 3 first" in restricted.hint.orEmpty())

        val protection = serviceStatusOf(ScreenServiceState.ADVANCED_PROTECTION)
        assertFalse(protection.enabled)
        assertTrue("Advanced Protection" in protection.hint.orEmpty() && "cannot be used" in protection.hint.orEmpty())

        val ready = serviceStatusOf(ScreenServiceState.READY)
        assertTrue(ready.enabled)
        assertNull(ready.hint)
        // Switched on in Android but not connected: on, which proves restricted settings were allowed, yet not usable.
        val starting = serviceStatusOf(ScreenServiceState.STARTING)
        assertTrue(starting.enabled)
        assertTrue("off and on again" in starting.hint.orEmpty())
        // Round 2, S6: until Android's settings have been read in the background, the screen says so and claims nothing.
        val checking = serviceStatusOf(ScreenServiceState.CHECKING)
        assertFalse(checking.enabled)
        assertEquals("Checking Android's settings. This takes a moment.", checking.hint)
        assertEquals(ScreenServiceState.CHECKING, ScreenControlUiState().service.state, "before the first state arrives the screen claims nothing")
        assertEquals("AB:CD:EF:01 … 89:AB", ScreenControlViewModel.fingerprint("abcdef01" + "23".repeat(26) + "89ab"))
    }

    // --- Screen control: "Set up phone control", the five steps ---

    private fun ScreenControlViewModel.step(step: SetupStep): SetupStepUi = uiState.value.checklist.of(step)

    private fun ScreenControlViewModel.status(step: SetupStep): StepStatus = step(step).status

    @Test
    fun `nothing set up yet - every step is not done, with what to do there, and the summary counts none`() = runTest(mainRule.dispatcher) {
        val app = started()
        app.screen.setState(ScreenServiceState.RESTRICTED)
        val vm = screen(app)
        val checklist = vm.uiState.value.checklist

        assertEquals(SetupStep.entries, checklist.steps.map { it.step }, "five steps, in the owner's order")
        assertEquals(listOf(1, 2, 3, 4, 5), checklist.steps.map { it.step.number })
        assertEquals(
            listOf(
                "Turn on Phone operator",
                "Turn on Screen control",
                "Allow restricted settings (Android blocks this for apps installed from a file)",
                "Turn on AI Control Center in Accessibility",
                "Choose the apps it may use",
            ),
            checklist.steps.map { it.step.title },
        )
        assertEquals(List(5) { StepStatus.NOT_DONE }, checklist.steps.map { it.status })
        assertEquals("0 of 5 done", checklist.summary)
        assertFalse(checklist.allDone)
        assertEquals("In Settings, switch on Phone operator.", vm.step(SetupStep.PHONE_OPERATOR).hint)
        assertEquals("Do step 1 first, then switch on Screen control.", vm.step(SetupStep.SCREEN_CONTROL).hint)
        assertEquals(RESTRICTED_SETTINGS_HINT, vm.step(SetupStep.RESTRICTED_SETTINGS).hint)
        assertEquals("Tap the three dots (⋮) at the top right, then Allow restricted settings.", RESTRICTED_SETTINGS_HINT)
        assertTrue("Probably blocked by restricted settings" in vm.step(SetupStep.ACCESSIBILITY).hint.orEmpty(), "the guess, on step 4")
        assertEquals("Pick at least one app agents may see and use.", vm.step(SetupStep.APPS).hint)
        assertEquals(
            "Step 3, Allow restricted settings (Android blocks this for apps installed from a file), Not done. " +
                "Tap the three dots (⋮) at the top right, then Allow restricted settings.",
            vm.step(SetupStep.RESTRICTED_SETTINGS).spoken,
        )
    }

    @Test
    fun `steps 1 and 2 follow the two switches in Settings`() = runTest(mainRule.dispatcher) {
        val app = started()
        app.screen.setState(ScreenServiceState.NOT_ENABLED)
        val vm = screen(app)

        app.settings.update { it.copy(operatorEnabled = true) }
        assertEquals(StepStatus.DONE, vm.status(SetupStep.PHONE_OPERATOR))
        assertNull(vm.step(SetupStep.PHONE_OPERATOR).hint, "no hint once done")
        assertEquals("Step 1, Turn on Phone operator, Done", vm.step(SetupStep.PHONE_OPERATOR).spoken)
        assertEquals(StepStatus.NOT_DONE, vm.status(SetupStep.SCREEN_CONTROL))
        assertEquals("In Settings, switch on Screen control.", vm.step(SetupStep.SCREEN_CONTROL).hint, "step 1 is done now")

        app.settings.update { it.copy(accessibilityOperatorEnabled = true) }
        assertEquals(StepStatus.DONE, vm.status(SetupStep.SCREEN_CONTROL))
        assertEquals("2 of 5 done", vm.uiState.value.checklist.summary)

        app.settings.update { it.copy(operatorEnabled = false) }
        assertEquals(StepStatus.NOT_DONE, vm.status(SetupStep.PHONE_OPERATOR))
        assertEquals("1 of 5 done", vm.uiState.value.checklist.summary)
    }

    @Test
    fun `step 3 is done once the service is switched on, not done before, and not needed below Android 13`() = runTest(mainRule.dispatcher) {
        val app = started()
        val vm = screen(app, sdkInt = 33)
        for (state in listOf(ScreenServiceState.CHECKING, ScreenServiceState.NOT_ENABLED, ScreenServiceState.RESTRICTED, ScreenServiceState.ADVANCED_PROTECTION)) {
            app.screen.setState(state)
            assertEquals(StepStatus.NOT_DONE, vm.status(SetupStep.RESTRICTED_SETTINGS), "$state: Android gives no way to read the flag")
            assertEquals(RESTRICTED_SETTINGS_HINT, vm.step(SetupStep.RESTRICTED_SETTINGS).hint)
        }
        // Android lets the owner switch the service on only after restricted settings were allowed: that proves it.
        for (state in listOf(ScreenServiceState.STARTING, ScreenServiceState.READY)) {
            app.screen.setState(state)
            assertEquals(StepStatus.DONE, vm.status(SetupStep.RESTRICTED_SETTINGS), "$state")
            assertNull(vm.step(SetupStep.RESTRICTED_SETTINGS).hint)
        }

        // Android 12 and earlier have no restricted settings: the step says so, whatever the service does.
        val old = screen(app, sdkInt = 32)
        for (state in ScreenServiceState.entries) {
            app.screen.setState(state)
            assertEquals(StepStatus.NOT_NEEDED, old.status(SetupStep.RESTRICTED_SETTINGS), "$state")
            assertNull(old.step(SetupStep.RESTRICTED_SETTINGS).hint)
        }
        assertEquals("Not needed on this phone", StepStatus.NOT_NEEDED.label)
        assertEquals(
            "Step 3, Allow restricted settings (Android blocks this for apps installed from a file), Not needed on this phone",
            old.step(SetupStep.RESTRICTED_SETTINGS).spoken,
        )
        app.screen.setState(ScreenServiceState.NOT_ENABLED)
        assertEquals("0 of 4 done", old.uiState.value.checklist.summary, "a step not needed is not counted")
    }

    @Test
    fun `step 4 is done only while Android reports the service on, with the reason and the D7 notice while it is not`() = runTest(mainRule.dispatcher) {
        val app = started()
        val vm = screen(app)
        app.screen.setState(ScreenServiceState.READY)
        assertEquals(StepStatus.DONE, vm.status(SetupStep.ACCESSIBILITY))
        assertNull(vm.step(SetupStep.ACCESSIBILITY).hint)

        for (state in ScreenServiceState.entries - ScreenServiceState.READY) {
            app.screen.setState(state)
            assertEquals(StepStatus.NOT_DONE, vm.status(SetupStep.ACCESSIBILITY), "$state")
            assertEquals(serviceStatusOf(state).hint, vm.step(SetupStep.ACCESSIBILITY).hint, "$state: the existing service-status logic")
        }

        // D7: Android switched it off; step 4 says why, once (no separate notice repeats it).
        app.screen.setState(ScreenServiceState.NOT_ENABLED)
        app.screen.switchedOffByAndroid.value = true
        assertEquals(SWITCHED_OFF, vm.step(SetupStep.ACCESSIBILITY).hint)
        app.screen.setState(ScreenServiceState.READY)
        assertEquals(StepStatus.DONE, vm.status(SetupStep.ACCESSIBILITY))
        assertNull(vm.step(SetupStep.ACCESSIBILITY).hint)
    }

    @Test
    fun `step 5 is done once one app is authorised and checked, and every step done says All set`() = runTest(mainRule.dispatcher) {
        val app = started()
        app.installSampleApps()
        app.certificates["org.example.notes"] = "12".repeat(32)
        app.screen.setState(ScreenServiceState.READY)
        app.settings.update { it.copy(operatorEnabled = true, accessibilityOperatorEnabled = true) }
        val vm = screen(app)
        assertEquals(StepStatus.NOT_DONE, vm.status(SetupStep.APPS))
        assertEquals("4 of 5 done", vm.uiState.value.checklist.summary)

        // A row without a certificate (authorised before apps were checked) is not trusted, so it does not count.
        app.graph.ownerOperatorApps.authorise("org.example.terminal", "Terminal", null)
        assertEquals(StepStatus.NOT_DONE, vm.status(SetupStep.APPS))
        assertEquals("Authorise your app again below, so it is checked.", vm.step(SetupStep.APPS).hint)

        vm.authorise("org.example.notes", "Notes")
        assertEquals(StepStatus.DONE, vm.status(SetupStep.APPS))
        val checklist = vm.uiState.value.checklist
        assertTrue(checklist.allDone)
        assertEquals(SETUP_ALL_SET, checklist.summary)
        assertEquals("All set. Ask the Operator agent to use an app.", SETUP_ALL_SET)
        assertTrue(checklist.steps.all { it.hint == null })

        // Stop is not a setup step, but the summary does not tell the owner to ask while it holds everything.
        vm.stop()
        assertEquals(SETUP_ALL_SET_STOPPED, vm.uiState.value.checklist.summary)
        vm.resume()
        assertEquals(SETUP_ALL_SET, vm.uiState.value.checklist.summary)

        vm.withdraw("org.example.notes")
        assertEquals(StepStatus.NOT_DONE, vm.status(SetupStep.APPS))
        assertEquals("4 of 5 done", vm.uiState.value.checklist.summary)
    }

    @Test
    fun `below Android 13, four steps done is All set`() = runTest(mainRule.dispatcher) {
        val app = started()
        app.installSampleApps()
        app.certificates["org.example.notes"] = "12".repeat(32)
        app.screen.setState(ScreenServiceState.READY)
        app.settings.update { it.copy(operatorEnabled = true, accessibilityOperatorEnabled = true) }
        val vm = screen(app, sdkInt = 32)
        assertEquals("3 of 4 done", vm.uiState.value.checklist.summary)
        vm.authorise("org.example.notes", "Notes")
        assertTrue(vm.uiState.value.checklist.allDone)
        assertEquals(SETUP_ALL_SET, vm.uiState.value.checklist.summary)
    }

    @Test
    fun `the tab follows the service and the switches, reads the service again when shown, and Stop and Resume are the owner's`() = runTest(mainRule.dispatcher) {
        val app = started()
        val refreshed = mutableListOf<Unit>()
        app.screen.setState(ScreenServiceState.RESTRICTED)
        val vm = screen(app, refreshed)
        assertEquals(1, refreshed.size, "read again when the tab is created")
        assertEquals(ScreenServiceState.RESTRICTED, vm.uiState.value.service.state)
        assertFalse(vm.uiState.value.operatorEnabled)
        vm.refresh()
        assertEquals(2, refreshed.size)

        app.screen.setState(ScreenServiceState.READY)
        app.settings.update { it.copy(operatorEnabled = true, accessibilityOperatorEnabled = true) }
        assertTrue(vm.uiState.value.ready)

        vm.stop()
        assertTrue(app.screen.stopped.value, "Stop goes to the screen operator's own switch")
        assertTrue(vm.uiState.value.stopped)
        assertFalse(vm.uiState.value.ready)
        vm.resume()
        assertFalse(app.screen.stopped.value)
        assertEquals("Resumed. Agents can use the authorised apps again.", vm.uiState.value.message?.text)
    }

    @Test
    fun `authorising an installed app records its certificate, Settings can be chosen, and the lock screen and unreadable certificates are refused`() = runTest(mainRule.dispatcher) {
        val app = started()
        app.installSampleApps()
        app.certificates["org.example.notes"] = "12".repeat(32)
        val vm = screen(app)

        vm.openPicker()
        val picker = assertNotNull(vm.uiState.value.picker)
        assertEquals(listOf("Notes", "Settings", "Terminal"), picker.apps.map { it.label })
        // Owner decision of 5 December 2026: the Settings app can be operated; its dangerous pages ask the owner first.
        assertTrue(picker.apps.first { it.packageName == "com.android.settings" }.selectable)

        vm.authorise("org.example.notes", "Notes")
        assertNull(vm.uiState.value.picker, "the picker closes")
        assertEquals("12".repeat(32), app.operatorApps.get("org.example.notes")?.signingCertSha256)
        val shown = vm.uiState.value.apps.single()
        assertTrue(shown.inEffect)
        assertEquals("Checked: this exact app. A look-alike app with the same name is not trusted.", shown.certificate)
        assertEquals("Signing certificate fingerprint: 12:12:12:12 … 12:12", shown.fingerprint)

        vm.openPicker()
        assertEquals("Authorised", vm.uiState.value.picker?.apps?.first { it.packageName == "org.example.notes" }?.note)
        vm.authorise("org.example.terminal", "Terminal")
        assertEquals(
            "Terminal could not be checked (its signing certificate could not be read), so it was not authorised. Is it still installed?",
            vm.uiState.value.message?.text,
        )
        assertNull(app.operatorApps.get("org.example.terminal"))
        // The lock screen stays protected: never operated.
        vm.authorise("com.android.systemui", "System UI")
        assertNull(app.operatorApps.get("com.android.systemui"))
        assertTrue("never operated" in vm.uiState.value.message?.text.orEmpty(), vm.uiState.value.message?.text)
    }

    /** Owner decision of 5 December 2026: one rule for every app, no per-app choice. An old stored choice changes nothing. */
    @Test
    fun `every authorised app follows one rule, and an old per-app choice changes nothing`() = runTest(mainRule.dispatcher) {
        val app = started()
        app.installSampleApps()
        app.certificates["org.example.notes"] = "12".repeat(32)
        val vm = screen(app)
        vm.authorise("org.example.notes", "Notes")

        vm.setPolicy("org.example.notes", ScreenActionPolicy.ASK_CONSEQUENTIAL_ONLY)
        assertEquals(ScreenPolicyText.rule("Notes"), vm.uiState.value.message?.text)
        vm.setPolicy("org.example.notes", ScreenActionPolicy.ASK_EVERY_ACTION)
        assertEquals(ScreenPolicyText.rule("Notes"), vm.uiState.value.message?.text, "the same rule, whatever was stored")
        vm.setPolicy("org.example.gone", ScreenActionPolicy.ASK_CONSEQUENTIAL_ONLY)
        assertEquals("That app is not authorised any more.", vm.uiState.value.message?.text)
        // The owner is told plainly what asks, and what can be missed.
        val rule = ScreenPolicyText.rule("Notes")
        assertTrue("without asking you" in rule && "sending a message, calling, buying or paying" in rule && "can be missed" in rule, rule)
        assertTrue("Password fields are never typed into" in rule)
    }

    @Test
    fun `an authorised app needs no per-agent choice, and withdrawing it removes old grants for it`() = runTest(mainRule.dispatcher) {
        // Owner decision of 5 December 2026: every agent with the screen tools may use an authorised app; nothing is given
        // per agent. Withdrawing the app still removes the grants an earlier version stored for it.
        val app = started()
        app.installSampleApps()
        app.certificates["org.example.notes"] = "12".repeat(32)
        val vm = screen(app)
        vm.authorise("org.example.notes", "Notes")
        val operator = app.id("Operator")

        vm.setAccess("org.example.notes", operator, AccessLevel.CHANGE)
        assertTrue("already allowed for every agent" in vm.uiState.value.message?.text.orEmpty(), vm.uiState.value.message?.text)
        assertEquals(emptyList(), app.permissions.observeAll().first())
        app.permissions.insert(
            PermissionGrant(GrantId("grt_old"), operator, OperatorCapabilities.SCREEN_OPERATE, CapabilityConstraint.App("org.example.notes"), GrantScope.ALWAYS, grantedAt = app.clock.current),
        )

        vm.withdraw("org.example.notes")
        assertEquals("Removed. Every permission for it was removed too, and no agent can operate it.", vm.uiState.value.message?.text)
        assertEquals(emptyList(), app.permissions.observeAll().first())
        assertEquals(emptyList(), vm.uiState.value.apps)
    }

    @Test
    fun `authorising an AI app here keeps the registry's display flag in step, and withdrawing clears it`() = runTest(mainRule.dispatcher) {
        val app = started()
        app.installSampleApps()
        app.graph.aiAppRegistry.discover()
        val vm = screen(app)

        vm.authorise("com.example.chatbot", "Example Chatbot")
        assertTrue(app.appNamed("Example Chatbot").accessibilityAuthorized)
        vm.withdraw("com.example.chatbot")
        assertFalse(app.appNamed("Example Chatbot").accessibilityAuthorized)
        assertNull(app.operatorApps.get("com.example.chatbot"))
    }

    @Test
    fun `an app authorised without a certificate is shown as not in effect`() = runTest(mainRule.dispatcher) {
        val app = started()
        app.operatorApps.upsert(com.aicontrolcenter.core.operator.OperatorApp("org.example.notes", "Notes", app.clock.current, signingCertSha256 = null))
        val shown = screen(app).uiState.value.apps.single()
        assertFalse(shown.inEffect)
        assertEquals("Not checked when it was authorised, so agents cannot use it. Authorise it again to check it.", shown.certificate)
        assertNull(shown.fingerprint)
    }

    // --- Requests ---

    private fun TestScope.requests(app: TestApp) =
        RequestsViewModel(app.graph.ownerRequests, app.graph.ownerGrants, app.graph.registryDirectory, app.graph.capabilities::info, app.clock, ZoneOffset.UTC, flowOf(Unit))
            .also { it.uiState.activeIn(backgroundScope) }

    @Test
    fun `U1 - a refused permission's card never says its calls are refused, as a refusal holds nothing back`() = runTest(mainRule.dispatcher) {
        // Owner decision of 5 December 2026: a refusal holds nothing back any more, so a refused permission's card never
        // says its calls are refused, nor offers to let it ask again. It stays in the history as a refusal.
        val app = started()
        val operator = app.id("Operator")
        val folder = CapabilityConstraint.Folder(FolderId("fld_documents"))
        val t0 = app.clock.current
        app.raise(
            samplePermission(operator, agentName = "Operator", id = "req_folder", createdAt = t0, minutes = 240)
                .copy(capability = OperatorCapabilities.FOLDERS_WRITE, constraint = folder, toolId = ToolId("folders.write"), targetLabel = "Documents", dataGoesTo = null),
        )
        app.graph.ownerRequests.deny(RequestId("req_folder"))
        val decided = app.ownerRequestStore.get(RequestId("req_folder"))!!.decidedAt!!
        app.clock.current = decided + 1_000
        val vm = requests(app)
        fun shown(id: String) = vm.uiState.value.requests.first { it.id.value == id }

        assertNull(shown("req_folder").askAgain, "nothing is held back")
        assertEquals("Denied", shown("req_folder").status.text, "the refusal stays in the history as a refusal")
    }

    @Test
    fun `B2 - the history offers nothing after a refusal, and still shows an agent let ask again earlier`() = runTest(mainRule.dispatcher) {
        // Owner decision of 5 December 2026: nothing is held back after a refusal, so nothing is offered. An agent an earlier
        // version let ask again is still shown as such.
        val app = started()
        val operator = app.id("Operator")
        app.raise(samplePermission(operator, agentName = "Operator", id = "req_refused", createdAt = app.clock.current, minutes = 240))
        app.raise(sampleApproval(operator, id = "req_denied_approval", createdAt = app.clock.current, minutes = 240))
        app.raise(samplePermission(app.id("Researcher"), id = "req_waiting", createdAt = app.clock.current, minutes = 240))
        app.graph.ownerRequests.deny(RequestId("req_refused"))
        app.graph.ownerRequests.deny(RequestId("req_denied_approval"))
        app.clock.current = app.ownerRequestStore.get(RequestId("req_refused"))!!.decidedAt!! + 1_000
        val vm = requests(app)
        fun shown(id: String) = vm.uiState.value.requests.first { it.id.value == id }

        assertNull(shown("req_refused").askAgain)
        assertNull(shown("req_denied_approval").askAgain)
        assertNull(shown("req_waiting").askAgain)

        vm.letAskAgain(RequestId("req_refused"))
        val opened = assertNotNull(shown("req_refused").askAgain)
        assertFalse(opened.canLetAskAgain)
        assertTrue(opened.text.startsWith("You let Operator ask again ("), opened.text)
        assertTrue(app.permissions.observeAll().first().isEmpty(), "nothing was given")
        vm.messageShown()
        assertNull(vm.uiState.value.message)

        vm.letAskAgain(RequestId("req_waiting"))
        assertEquals("Only a permission you refused keeps an agent from asking again.", vm.uiState.value.message?.text)
        assertNull(app.ownerRequestStore.get(RequestId("req_waiting"))?.askAgainAt)
    }

    @Test
    fun `the history lists every request newest first and filters by kind, outcome and agent`() = runTest(mainRule.dispatcher) {
        val app = started()
        val now = app.clock.current
        val operator = app.id("Operator")
        val researcher = app.id("Researcher")
        app.raise(sampleApproval(operator, id = "req_a", createdAt = now - 3_000))
        app.raise(samplePermission(researcher, id = "req_b", createdAt = now - 2_000))
        app.raise(samplePermission(operator, agentName = "Operator", id = "req_c", createdAt = now - 1_000, taskId = null, rootId = null))
        app.raise(sampleApproval(operator, id = "req_old", createdAt = now - 2 * 60 * 60_000L, minutes = 5))
        app.graph.ownerRequests.deny(RequestId("req_a"))
        app.graph.ownerRequests.grant(RequestId("req_c"), GrantScope.ALWAYS)
        val vm = requests(app)

        assertEquals(listOf("req_c", "req_b", "req_a", "req_old"), vm.uiState.value.requests.map { it.id.value })
        assertEquals(listOf("Operator", "Researcher"), vm.uiState.value.agents.map { it.name })

        vm.setKind(OwnerRequestKind.APPROVAL)
        assertEquals(listOf("req_a", "req_old"), vm.uiState.value.requests.map { it.id.value })
        vm.setOutcome(RequestOutcome.EXPIRED)
        assertEquals(listOf("req_old"), vm.uiState.value.requests.map { it.id.value }, "pending past its expiry counts as expired")
        vm.setKind(OwnerRequestKind.APPROVAL)
        assertNull(vm.uiState.value.filter.kind, "tapping the chosen kind again clears it")

        vm.clearFilter()
        vm.setOutcome(RequestOutcome.WAITING)
        assertEquals(listOf("req_b"), vm.uiState.value.requests.map { it.id.value })
        vm.setOutcome(RequestOutcome.ALLOWED)
        assertEquals(listOf("req_c"), vm.uiState.value.requests.map { it.id.value })
        assertEquals("Always allowed", vm.uiState.value.requests.single().status.text)

        vm.clearFilter()
        vm.setAgent(researcher)
        assertEquals(listOf("req_b"), vm.uiState.value.requests.map { it.id.value })
        assertEquals(4, vm.uiState.value.total)
        assertTrue(vm.uiState.value.filter.isActive)
    }

    @Test
    fun `an empty history is empty`() = runTest(mainRule.dispatcher) {
        val app = started()
        val state = requests(app).uiState.value
        assertFalse(state.isLoading)
        assertEquals(emptyList(), state.requests)
        assertFalse(state.filter.isActive)
    }

    @Test
    fun `the folder and app access levels name what they give`() {
        assertEquals(listOf("No access", "Read", "Read and change"), FoldersViewModel.KIND.labels)
        assertEquals(listOf("No access", "See", "See and use"), ScreenControlViewModel.KIND.labels)
        assertEquals(OperatorCapabilities.SCREEN_OPERATE, ScreenControlViewModel.KIND.change)
        assertEquals("Folder “removed folder”", PermissionsViewModel.targetLabel(CapabilityConstraint.Folder(FolderId("fld_x")), emptyList(), emptyList()))
        assertEquals("App “org.example.notes”", PermissionsViewModel.targetLabel(CapabilityConstraint.App("org.example.notes"), emptyList(), emptyList()))
    }

    @Test
    fun `installed app info needs a package name to be offered`() = runTest(mainRule.dispatcher) {
        val app = started()
        app.scanner.installed = listOf(InstalledAppInfo("", "Nameless"), InstalledAppInfo("org.example.notes", "Notes"))
        val vm = screen(app)
        vm.openPicker()
        assertEquals(listOf("Notes"), vm.uiState.value.picker?.apps?.map { it.label })
        vm.closePicker()
        assertNull(vm.uiState.value.picker)
    }
}
