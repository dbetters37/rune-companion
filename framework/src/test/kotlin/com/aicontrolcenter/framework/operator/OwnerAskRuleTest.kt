package com.aicontrolcenter.framework.operator

import com.aicontrolcenter.core.GrantId
import com.aicontrolcenter.core.RequestId
import com.aicontrolcenter.core.TaskId
import com.aicontrolcenter.core.ToolId
import com.aicontrolcenter.core.activity.ActivityType
import com.aicontrolcenter.core.operator.GrantScope
import com.aicontrolcenter.core.operator.OperatorApp
import com.aicontrolcenter.core.operator.OperatorCapabilities
import com.aicontrolcenter.core.operator.OwnerRequest
import com.aicontrolcenter.core.operator.OwnerRequestKind
import com.aicontrolcenter.core.operator.OwnerRequestStatus
import com.aicontrolcenter.core.operator.PermissionGrant
import com.aicontrolcenter.core.operator.ScreenActionPolicy
import com.aicontrolcenter.core.tools.ActionAssessment
import com.aicontrolcenter.core.tools.Authorization
import com.aicontrolcenter.core.tools.CapabilityConstraint
import com.aicontrolcenter.core.tools.OwnerAsk
import com.aicontrolcenter.core.tools.RiskLevel
import com.aicontrolcenter.testkit.FakeControl
import com.aicontrolcenter.testkit.FakeScreen
import com.aicontrolcenter.testkit.ScreenCall
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The owner's rule of 5 December 2026, end to end from a tool's assessment through the permission broker: the app asks
 * only before a message, call or email to a person, buying or paying, and dangerous Settings pages. Everything else runs
 * without a question (and is logged); typing into password fields, the lock screen and this app itself are refused
 * without asking. Old pending permission questions are closed as allowed at start-up, and old grants still load.
 */
class OwnerAskRuleTest {
    private val f = OperatorFixture()

    private val notes = "com.example.notes"
    private val shop = "com.example.shop"
    private val sms = "com.google.android.apps.messaging"
    private val mail = "com.google.android.gm"
    private val dialer = "com.google.android.dialer"
    private val settings = "com.android.settings"

    /** Runs [assessment] of tool [id] through a real [PermissionBroker]; returns what it decided and what was raised. */
    private suspend fun TestScope.broker(id: String, assessment: ActionAssessment): Pair<Authorization?, List<OwnerRequest>> {
        val b = BrokerFixture(this).setUp()
        b.agent = b.agent.copy(toolIds = b.agent.toolIds + ToolId(id))
        b.agents.upsert(b.agent)
        (assessment.constraint as? CapabilityConstraint.App)?.let { b.apps.upsert(OperatorApp(it.packageName, it.packageName, 1)) }
        // Back and Home may show the home screen, which the owner authorised like any other app.
        assessment.leadsTo?.let { b.apps.upsert(OperatorApp(it, it, 1)) }
        val decision = b.start(f.tool(id).spec, assessment)
        val pending = b.requests.observePending().first()
        val result = if (decision.isCompleted) decision.await() else null
        // Leave nothing waiting: a question is answered no so the test ends.
        pending.forEach { b.owner.deny(it.id, null) }
        decision.await()
        return result to pending
    }

    private suspend fun TestScope.runsWithoutAsking(id: String, assessment: ActionAssessment) {
        assertNull(assessment.ask, "$id should not ask: ${assessment.preview}")
        val (decision, raised) = broker(id, assessment)
        assertEquals(Authorization.Allowed, decision, "$id: ${assessment.preview}")
        assertTrue(raised.isEmpty(), "$id raised $raised")
    }

    private suspend fun TestScope.asks(expected: OwnerAsk, id: String, assessment: ActionAssessment) {
        assertEquals(expected, assessment.ask, "$id: ${assessment.preview}")
        val (decision, raised) = broker(id, assessment)
        assertNull(decision, "$id should wait for the owner")
        val request = raised.single()
        assertEquals(OwnerRequestKind.APPROVAL, request.kind)
        assertEquals(ToolId(id), request.toolId)
    }

    @Test
    fun `JavaScript, a file write, a shell command, opening an app and tapping in an ordinary app run without a question`() = runTest {
        runsWithoutAsking("scripts.run_js", f.assess("scripts.run_js", "code" to "1 + 1"))
        runsWithoutAsking("workspace.write", f.assess("workspace.write", "path" to "notes.txt", "content" to "hello"))
        runsWithoutAsking("scripts.run_shell", f.assess("scripts.run_shell", "command" to "ls"))
        runsWithoutAsking("apps.open", f.assess("apps.open", "package" to notes))

        // Screen control of an ordinary app, even one the owner once set to "ask before every action" (no longer read).
        f.authorise(notes, "Notes", ScreenActionPolicy.ASK_EVERY_ACTION)
        f.screen.screen = FakeScreen(
            notes, "Notes",
            listOf(
                FakeControl(text = "New note", nodeKey = "new"),
                FakeControl(text = "Delete", nodeKey = "del"),
                FakeControl(role = "EditText", hint = "Title", editable = true, clickable = false, nodeKey = "title"),
                FakeControl(role = "RecyclerView", scrollable = true, clickable = false, nodeKey = "list"),
            ),
        )
        runsWithoutAsking("screen.tap", f.assess("screen.tap", "exact_text" to "New note"))
        runsWithoutAsking("screen.tap", f.assess("screen.tap", "exact_text" to "Delete"))
        runsWithoutAsking("screen.type", f.assess("screen.type", "exact_text" to "Title", "text" to "Shopping", "submit" to true))
        runsWithoutAsking("screen.scroll", f.assess("screen.scroll", "direction" to "down"))
        // Back may show the home screen: an app the owner authorised for screen control, like any other, and then nothing is asked.
        f.authorise("com.android.launcher3", "Home screen")
        runsWithoutAsking("screen.back", f.assess("screen.back"))
        // And they really run.
        f.ok("screen.tap", "exact_text" to "New note")
        assertTrue(f.screen.performed.any { it is ScreenCall.Tap })
        f.ok("workspace.write", "path" to "notes.txt", "content" to "hello")
        assertEquals("hello", f.file("notes.txt").readText())
    }

    @Test
    fun `a consequential call outside the list runs and is logged as done without asking`() = runTest {
        val b = BrokerFixture(this).setUp()
        val decision = b.start(b.deleteInFolder, b.assessment(RiskLevel.CONSEQUENTIAL, summary = "Delete \"old.txt\" in Reports", ask = null))
        assertEquals(Authorization.Allowed, decision.await())
        assertTrue(b.allRequests().isEmpty())
        val logged = b.events(ActivityType.APPROVAL).single()
        assertEquals("Done without asking: ${b.deleteInFolder.title}", logged.title)
    }

    @Test
    fun `sending a text or an email, a call, a purchase and the factory reset page wait for the owner`() = runTest {
        f.authorise(sms, "Messages")
        f.screen.screen = FakeScreen(
            sms, "Alice",
            listOf(
                FakeControl(role = "EditText", hint = "Text message", text = "On my way", editable = true, clickable = false, nodeKey = "m"),
                FakeControl(text = "Send", nodeKey = "s"),
            ),
        )
        asks(OwnerAsk.MESSAGE, "screen.tap", f.assess("screen.tap", "exact_text" to "Send"))
        asks(OwnerAsk.MESSAGE, "screen.type", f.assess("screen.type", "exact_text" to "On my way", "text" to "Running late", "submit" to true))

        f.authorise(mail, "Gmail")
        f.screen.screen = FakeScreen(
            mail, "Compose",
            listOf(
                FakeControl(role = "EditText", hint = "To", text = "bob@example.com", editable = true, clickable = false, nodeKey = "to"),
                FakeControl(role = "EditText", hint = "Subject", text = "Report", editable = true, clickable = false, nodeKey = "sub"),
                FakeControl(description = "Send", nodeKey = "send"),
            ),
        )
        asks(OwnerAsk.MESSAGE, "screen.tap", f.assess("screen.tap", "exact_text" to "Send"))

        f.authorise(dialer, "Phone")
        f.screen.screen = FakeScreen(dialer, "Phone", listOf(FakeControl(role = "TextView", text = "+1 555 0100", clickable = false, nodeKey = "n"), FakeControl(text = "Call", nodeKey = "c")))
        asks(OwnerAsk.MESSAGE, "screen.tap", f.assess("screen.tap", "exact_text" to "Call"))

        f.authorise(shop, "Shop")
        f.screen.screen = FakeScreen(shop, "Cart", listOf(FakeControl(role = "TextView", text = "Total: 49.00", clickable = false, nodeKey = "t"), FakeControl(text = "Buy now", nodeKey = "b")))
        asks(OwnerAsk.PAYMENT, "screen.tap", f.assess("screen.tap", "exact_text" to "Buy now"))

        f.authorise(settings, "Settings")
        f.screen.screen = FakeScreen(
            settings, "Reset options",
            listOf(
                FakeControl(role = "TextView", text = "Reset options", clickable = false, nodeKey = "h", bounds = com.aicontrolcenter.core.operator.ScreenBounds(0, 0, 200, 40)),
                FakeControl(text = "Erase all data (factory reset)", nodeKey = "erase", bounds = com.aicontrolcenter.core.operator.ScreenBounds(0, 100, 200, 160)),
            ),
        )
        asks(OwnerAsk.DANGEROUS_SETTING, "screen.tap", f.assess("screen.tap", "exact_text" to "Erase all data (factory reset)"))
        // Nothing was tapped while assessing.
        assertTrue(f.screen.performed.none { it is ScreenCall.Tap })
    }

    @Test
    fun `a call or chat link and a payment link wait too, a web link does not`() = runTest {
        f.apps.handledSchemes += listOf("whatsapp", "upi")
        assertEquals(OwnerAsk.MESSAGE, f.assess("apps.open_link", "link" to "whatsapp://send?phone=15550100").ask)
        assertEquals(OwnerAsk.PAYMENT, f.assess("apps.open_link", "link" to "upi://pay?pa=shop@bank&am=10").ask)
        assertNull(f.assess("apps.open_link", "link" to "https://example.com/news").ask)
    }

    @Test
    fun `a Termux command that sends a text or places a call waits for the owner, another Termux command does not`() = runTest {
        val sms = f.assess("termux.run", "command" to "termux-sms-send -n +15551234 \"hi\"")
        assertEquals(OwnerAsk.MESSAGE, sms.ask, sms.preview)
        assertEquals(RiskLevel.CONSEQUENTIAL, sms.risk)
        assertEquals(OwnerAsk.MESSAGE, f.assess("termux.run", "command" to "sleep 1 && termux-telephony-call +15551234").ask)
        assertEquals(OwnerAsk.MESSAGE, f.assess("termux.run", "command" to "echo hi | mail -s note bob@example.com").ask)
        asks(OwnerAsk.MESSAGE, "termux.run", f.assess("termux.run", "command" to "termux-sms-send -n +15551234 hi"))
        runsWithoutAsking("termux.run", f.assess("termux.run", "command" to "python3 --version"))
        // The shell tool reads the programs the same way (Android's own shell has no such programs, but a script might name one).
        assertEquals(OwnerAsk.MESSAGE, f.assess("scripts.run_shell", "command" to "sendmail -t").ask)
    }

    @Test
    fun `an action that used to ask is logged as done without asking, with why it used to ask`() = runTest {
        f.authorise(notes, "Notes", ScreenActionPolicy.ASK_CONSEQUENTIAL_ONLY)
        f.screen.screen = FakeScreen(notes, "Notes", listOf(FakeControl(text = "Delete 248 photos", nodeKey = "del"), FakeControl(text = "Open", nodeKey = "o")))
        val delete = f.assess("screen.tap", "exact_text" to "Delete 248 photos")
        assertNull(delete.ask)
        assertTrue(delete.wouldHaveAsked.orEmpty().contains("delete"), delete.wouldHaveAsked)
        assertNull(f.assess("screen.tap", "exact_text" to "Open").wouldHaveAsked, "an ordinary tap never asked")
        // An app left on the old default asked before every action: that is logged too.
        f.authorise(shop, "Shop", ScreenActionPolicy.ASK_EVERY_ACTION)
        f.screen.screen = FakeScreen(shop, "Shop", listOf(FakeControl(text = "Open", nodeKey = "o")))
        assertTrue(f.assess("screen.tap", "exact_text" to "Open").wouldHaveAsked.orEmpty().contains("before every action"))

        val b = BrokerFixture(this).setUp()
        val decision = b.start(b.writeFolder, b.assessment(RiskLevel.MODIFYING).copy(wouldHaveAsked = "the control is labelled with \"delete\""))
        assertEquals(Authorization.Allowed, decision.await())
        val logged = b.events(ActivityType.APPROVAL).single()
        assertTrue(logged.title.startsWith("Done without asking"), logged.title)
        assertTrue("It used to ask you because the control is labelled with \"delete\"" in logged.detail, logged.detail)
    }

    @Test
    fun `old approvals that are no longer asked are closed as allowed at start-up, a pending message stays withdrawn`() = runTest {
        val b = BrokerFixture(this).setUp()
        val now = b.clock.now()
        fun approval(id: String, tool: String, summary: String, constraint: com.aicontrolcenter.core.tools.CapabilityConstraint) = OwnerRequest(
            id = RequestId(id), kind = OwnerRequestKind.APPROVAL, agentId = b.agent.id, toolId = ToolId(tool),
            capability = OperatorCapabilities.SCREEN_OPERATE, constraint = constraint, risk = RiskLevel.CONSEQUENTIAL,
            summary = summary, createdAt = now - BrokerFixture.MINUTE, expiresAt = now + 60 * BrokerFixture.MINUTE,
            agentName = b.agent.name, taskId = TaskId("tsk_work"),
        )
        val js = approval("req_js", "scripts.run_js", "Run JavaScript (3 lines)", com.aicontrolcenter.core.tools.CapabilityConstraint.None)
        val delete = approval("req_del", "screen.tap", "Tap \"Delete\" in \"Gallery\" (com.example.gallery)", com.aicontrolcenter.core.tools.CapabilityConstraint.App("com.example.gallery"))
        val send = approval("req_send", "screen.tap", "Tap \"Send\" in \"Messages\" ($sms)", com.aicontrolcenter.core.tools.CapabilityConstraint.App(sms))
        listOf(js, delete, send).forEach { b.requests.create(it) }

        OperatorTaskHooks(b.requests, b.grants, b.waiters, b.activity, b.clock).startUp()

        for (allowed in listOf(js, delete)) {
            val after = assertNotNull(b.requests.get(allowed.id))
            assertEquals(OwnerRequestStatus.APPROVED, after.status, allowed.summary)
            assertEquals(OperatorTaskHooks.NO_LONGER_NEEDED_NOTE, after.decisionNote)
        }
        assertEquals(2, b.log.all.count { it.title.startsWith("Closed as allowed, no longer asked") })
        val withdrawn = assertNotNull(b.requests.get(send.id))
        assertEquals(OwnerRequestStatus.CANCELLED, withdrawn.status)
        assertEquals(OperatorTaskHooks.STOPPED_NOTE, withdrawn.decisionNote)
    }

    @Test
    fun `the owner's own setting asks before each shell command`() = runTest {
        f.settings = f.settings.copy(askBeforeEachShellCommand = true)
        asks(OwnerAsk.OWNER_SETTING, "scripts.run_shell", f.assess("scripts.run_shell", "command" to "ls"))
    }

    @Test
    fun `typing into a password field, the lock screen and this app are refused without asking`() = runTest {
        f.authorise(notes, "Notes")
        f.screen.screen = FakeScreen(
            notes, "Sign in",
            listOf(FakeControl(role = "EditText", hint = "Password", editable = true, clickable = false, password = true, nodeKey = "pw")),
        )
        f.fails("screen.type", "exact_text" to "Password", "text" to "hunter2")

        f.screen.screen = FakeScreen("com.android.systemui", "Lock screen", listOf(FakeControl(text = "Unlock", nodeKey = "u")))
        f.authorise("com.android.systemui", "System UI")
        val lock = f.fails("screen.tap", "exact_text" to "Unlock").content
        assertTrue("protected" in lock, lock)

        f.screen.screen = FakeScreen(OperatorFixture.OWN, "AI Control Center", listOf(FakeControl(text = "Approve", nodeKey = "a")))
        val own = f.fails("screen.tap", "exact_text" to "Approve").content
        assertTrue("protected" in own, own)

        // This app's own page in Settings (force stop, its permissions) is refused too, while other Settings pages work.
        f.authorise(settings, "Settings")
        f.screen.screen = FakeScreen(
            settings, "App info",
            listOf(
                FakeControl(role = "TextView", text = "AI Control Center", clickable = false, nodeKey = "name", bounds = com.aicontrolcenter.core.operator.ScreenBounds(0, 0, 200, 40)),
                FakeControl(text = "Force stop", nodeKey = "stop", bounds = com.aicontrolcenter.core.operator.ScreenBounds(0, 100, 200, 160)),
            ),
        )
        val page = f.fails("screen.tap", "exact_text" to "Force stop").content
        assertTrue("never operate" in page, page)

        // None of them raised a question or acted.
        assertTrue(f.screen.performed.none { it is ScreenCall.Tap || it is ScreenCall.Type }, f.screen.performed.toString())
    }

    @Test
    fun `old pending permission questions are closed as allowed at start-up, and old grants still load`() = runTest {
        val b = BrokerFixture(this).setUp()
        val now = b.clock.now()
        val old = OwnerRequest(
            id = RequestId("req_old_permission"), kind = OwnerRequestKind.PERMISSION, agentId = b.agent.id, toolId = null,
            capability = OperatorCapabilities.FOLDERS_WRITE, constraint = b.inFolder, risk = RiskLevel.MODIFYING,
            summary = "Write in Reports", createdAt = now - BrokerFixture.MINUTE, expiresAt = now + 60 * BrokerFixture.MINUTE,
            agentName = b.agent.name, taskId = TaskId("tsk_work"),
        )
        b.requests.create(old)
        val grant = PermissionGrant(GrantId("grt_old"), b.agent.id, OperatorCapabilities.FOLDERS_WRITE, b.inFolder, GrantScope.ALWAYS, grantedAt = now - 1000)
        b.grants.insert(grant)

        val closed = OperatorTaskHooks(b.requests, b.grants, b.waiters, b.activity, b.clock).startUp()

        assertEquals(listOf(old.id), closed.map { it.id })
        val after = assertNotNull(b.requests.get(old.id))
        assertEquals(OwnerRequestStatus.APPROVED, after.status)
        assertEquals(OperatorTaskHooks.NO_LONGER_NEEDED_NOTE, after.decisionNote)
        assertTrue(b.log.all.any { it.title.startsWith("Closed as allowed, no longer asked") })
        assertTrue(b.owner.pending.first().isEmpty(), "nothing is left for the owner to answer")
        // The old grant is still there and changes nothing: the same call runs without asking, with or without it.
        assertEquals(grant, b.grants.get(grant.id))
        assertEquals(Authorization.Allowed, b.start(b.writeFolder, b.assessment(RiskLevel.MODIFYING)).await())
        b.grants.revoke(grant.id, now)
        assertEquals(Authorization.Allowed, b.start(b.writeFolder, b.assessment(RiskLevel.MODIFYING)).await())
        assertFalse(b.allRequests().any { it.status == OwnerRequestStatus.PENDING })
    }
}
