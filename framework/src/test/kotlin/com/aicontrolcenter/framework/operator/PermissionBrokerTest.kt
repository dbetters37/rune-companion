package com.aicontrolcenter.framework.operator

import com.aicontrolcenter.core.FolderId
import com.aicontrolcenter.core.GrantId
import com.aicontrolcenter.core.ModelId
import com.aicontrolcenter.core.RequestId
import com.aicontrolcenter.core.TaskId
import com.aicontrolcenter.core.activity.ActivityType
import com.aicontrolcenter.core.operator.DecideResult
import com.aicontrolcenter.core.operator.GrantScope
import com.aicontrolcenter.core.operator.OperatorCapabilities
import com.aicontrolcenter.core.operator.OwnerRequest
import com.aicontrolcenter.core.operator.OwnerRequestKind
import com.aicontrolcenter.core.operator.OwnerRequestQueue
import com.aicontrolcenter.core.operator.OwnerRequestStatus
import com.aicontrolcenter.core.operator.PermissionGrant
import com.aicontrolcenter.core.tasks.TaskKind
import com.aicontrolcenter.core.tasks.TaskRecord
import com.aicontrolcenter.core.tasks.TaskRequester
import com.aicontrolcenter.core.tasks.TaskStatus
import com.aicontrolcenter.core.tasks.withPausableTimeout
import com.aicontrolcenter.core.tools.Authorization
import com.aicontrolcenter.core.tools.Capability
import com.aicontrolcenter.core.tools.CapabilityConstraint
import com.aicontrolcenter.core.tools.RiskLevel
import com.aicontrolcenter.framework.agents.AgentTurnInfo
import com.aicontrolcenter.framework.operator.BrokerFixture.Companion.MINUTE
import com.aicontrolcenter.framework.operator.BrokerFixture.Companion.START
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.testTimeSource
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class PermissionBrokerTest {
    private suspend fun TestScope.fixture(queue: (OwnerRequestQueue) -> OwnerRequestQueue = { it }) = BrokerFixture(this, queue).setUp()

    private fun Authorization.reason(): String = assertIs<Authorization.Denied>(this).reason

    private val modifying get() = RiskLevel.MODIFYING

    @Test
    fun `steps 1 to 3 refuse on facts read now, before anything is put to the owner`() = runTest {
        val f = fixture()
        suspend fun refused(spec: com.aicontrolcenter.core.tools.ToolSpec, assessment: com.aicontrolcenter.core.tools.ActionAssessment, expect: String) {
            val reason = f.broker.authorize(spec, assessment, f.context()).reason()
            assertTrue(expect in reason, "expected \"$expect\" in: $reason")
        }
        // The run's snapshot of the agent still has the tool; the stored agent does not.
        f.agents.upsert(f.agent.copy(toolIds = f.agent.toolIds - f.writeFolder.id))
        refused(f.writeFolder, f.assessment(modifying), "is not switched on for Operator")
        f.agents.upsert(f.agent)
        refused(f.writeFolder, f.assessment(modifying, constraint = CapabilityConstraint.None), "wrong kind of target")
        refused(f.writeFolder, f.assessment(modifying, constraint = CapabilityConstraint.Folder(FolderId("fld_gone"))), "removed")
        refused(f.tap, f.assessment(modifying, constraint = CapabilityConstraint.App("com.unknown.app")), "not an app the owner authorised")
        refused(f.tap, f.assessment(modifying, constraint = CapabilityConstraint.App(BrokerFixture.OWN_PACKAGE)), "protected app")
        // Android's Settings app is no longer protected: it is operated once authorised, and its dangerous pages ask.
        refused(f.tap, f.assessment(modifying, constraint = CapabilityConstraint.App("com.android.settings")), "not an app the owner authorised")
        refused(f.home, f.assessment(modifying, constraint = f.inNotes, leadsTo = "com.example.launcher"), "hand control to another app")
        f.screenStopped.value = true
        refused(f.tap, f.assessment(modifying, constraint = f.inNotes), "pressed Stop")
        f.screenStopped.value = false
        f.settings.update { it.copy(accessibilityOperatorEnabled = false) }
        refused(f.tap, f.assessment(modifying, constraint = f.inNotes), "Screen control is switched off")
        f.settings.update { it.copy(accessibilityOperatorEnabled = true, localOnlyMode = true) }
        refused(f.readPage, f.assessment(constraint = CapabilityConstraint.None, dataGoesTo = "example.com"), "Local-only mode")
        f.settings.update { it.copy(localOnlyMode = false, operatorEnabled = false) }
        refused(f.writeFolder, f.assessment(modifying), "Phone operator is switched off")
        // OPERATOR-OFF: the refusal carries the gate's code, so owner screens never judge it by its words.
        val off = f.broker.authorize(f.writeFolder, f.assessment(modifying), f.context()) as com.aicontrolcenter.core.tools.Authorization.Denied
        assertEquals(com.aicontrolcenter.core.operator.OperatorGate.OPERATOR_OFF_CODE, off.refusal)
        f.settings.update { it.copy(operatorEnabled = true) }
        val unknown = BrokerFixture.spec("made.up", Capability("made.up"), RiskLevel.SAFE)
        f.agents.upsert(f.agent.copy(toolIds = f.agent.toolIds + unknown.id))
        refused(unknown, f.assessment(constraint = CapabilityConstraint.None), "not a permission this app knows")
        val other = f.broker.authorize(unknown, f.assessment(constraint = CapabilityConstraint.None), f.context()) as com.aicontrolcenter.core.tools.Authorization.Denied
        assertEquals(null, other.refusal, "every other refusal has no code")
        f.agents.upsert(f.agent.copy(enabled = false))
        refused(f.writeFolder, f.assessment(modifying), "Operator is switched off")
        f.agents.delete(f.agent.id)
        refused(f.writeFolder, f.assessment(modifying), "no longer exists")
        assertTrue(f.allRequests().isEmpty(), "nothing the broker refuses is put to the owner")
    }

    @Test
    fun `a refusal comes before the question, and a call that asks raises one approval`() = runTest {
        val f = fixture()
        // A consequential call on a removed folder is refused, not asked about.
        f.broker.authorize(f.deleteInFolder, f.assessment(RiskLevel.CONSEQUENTIAL, CapabilityConstraint.Folder(FolderId("fld_gone"))), f.context()).reason()
        assertTrue(f.allRequests().isEmpty())
        // No permission is asked first: one approval of this one action.
        val call = f.start(f.deleteInFolder, f.assessment(RiskLevel.CONSEQUENTIAL, summary = "Delete \"2024.csv\" in Reports", details = listOf("1 file, 3 KB")))
        val approval = f.pending()
        assertEquals(OwnerRequestKind.APPROVAL, approval.kind)
        f.owner.approve(approval.id)
        assertEquals(Authorization.AllowedByOwner(listOf(approval.id)), call.await())
        assertEquals(1, f.allRequests().size)
    }

    @Test
    fun `no grant is needed - every capability runs without asking, and its first use is logged as done without asking`() = runTest {
        val f = fixture()
        assertEquals(Authorization.Allowed, f.broker.authorize(f.readWorkspace, f.assessment(constraint = CapabilityConstraint.None), f.context()))
        assertEquals(Authorization.Allowed, f.broker.authorize(f.clockTool, f.assessment(constraint = CapabilityConstraint.None), f.context(task = null)))
        // Capabilities that used to need the owner's grant, with no grant stored.
        assertEquals(Authorization.Allowed, f.broker.authorize(f.readFolder, f.assessment(), f.context()))
        assertEquals(Authorization.Allowed, f.broker.authorize(f.writeFolder, f.assessment(modifying), f.context(task = null)))
        assertEquals(Authorization.Allowed, f.broker.authorize(f.writeFolder, f.assessment(modifying), f.context(task = "tsk_other")))
        assertEquals(Authorization.Allowed, f.broker.authorize(f.tap, f.assessment(modifying, constraint = f.inNotes), f.context()))
        assertTrue(f.allRequests().isEmpty())
        assertTrue(f.grants.observeAll().first().isEmpty(), "and nothing is granted either")
        val logged = f.events(ActivityType.PERMISSION).map { it.title }
        assertEquals(1, logged.count { it == "Done without asking: Change a shared folder" }, logged.toString())
        assertTrue(f.events(ActivityType.PERMISSION).all { it.data?.get("withoutAsking")?.jsonPrimitive?.content == "true" })
    }

    @Test
    fun `a call that asks raises an approval with the call's preview and why it is asked, and each call is asked about again`() = runTest {
        val f = fixture()
        val call = f.start(f.writeFolder, f.assessment(RiskLevel.CONSEQUENTIAL, details = listOf("12 bytes")), f.context(conversation = "cnv_1"))
        assertTrue(call.isActive, "the call waits for the owner")
        val request = f.pending()
        assertEquals(OwnerRequestKind.APPROVAL, request.kind)
        assertEquals(f.agent.id, request.agentId)
        assertEquals(f.writeFolder.id, request.toolId)
        assertEquals(OperatorCapabilities.FOLDERS_WRITE, request.capability)
        assertEquals(f.inFolder, request.constraint)
        assertEquals(RiskLevel.CONSEQUENTIAL, request.risk)
        assertEquals("Write \"notes.txt\" in Reports", request.summary)
        assertTrue(request.details.first().startsWith("You are asked because it sends a message to another person"), request.details.toString())
        assertEquals("12 bytes", request.details.last())
        assertEquals(TaskId("tsk_work"), request.taskId)
        assertEquals(TaskId("tsk_root"), request.rootId)
        assertEquals("cnv_1", request.conversationId?.value)
        assertEquals("Operator", request.agentName)
        assertEquals("Title of folders.write", request.toolTitle)
        assertEquals("Reports", request.targetLabel)
        assertEquals(listOf("agt_director"), request.delegationChain.map { it.value })
        assertEquals(request.createdAt + 30 * MINUTE, request.expiresAt)
        assertNull(request.reason, "a tool call carries no agent text")

        f.owner.approve(request.id)
        assertEquals(Authorization.AllowedByOwner(listOf(request.id)), call.await())
        // A yes covers that call only: the same call again is asked about again.
        val again = f.start(f.writeFolder, f.assessment(RiskLevel.CONSEQUENTIAL))
        assertNotEquals(request.id, f.pending().id)
        again.cancel()
    }

    @Test
    fun `an approval is asked every time, whatever was granted before, and grants nothing`() = runTest {
        val f = fixture()
        // A grant an older version of the app stored: still loaded, and it changes nothing.
        f.grants.insert(PermissionGrant(GrantId("grt_always"), f.agent.id, OperatorCapabilities.FOLDERS_WRITE, f.inFolder, GrantScope.ALWAYS, grantedAt = 1))
        repeat(2) { round ->
            val call = f.start(f.deleteInFolder, f.assessment(RiskLevel.CONSEQUENTIAL, summary = "Delete \"$round.csv\" in Reports", details = listOf("1 file", "3 KB"), dataGoesTo = "the trash"))
            val approval = f.pending()
            assertEquals(OwnerRequestKind.APPROVAL, approval.kind)
            assertEquals("Delete \"$round.csv\" in Reports", approval.summary)
            assertEquals(listOf("1 file", "3 KB"), approval.details.drop(1), "the exact preview, after why it is asked")
            assertEquals("the trash", approval.dataGoesTo)
            assertTrue(approval.offeredScopes.isEmpty())
            assertIs<DecideResult.NotAccepted>(f.owner.grant(approval.id, GrantScope.ALWAYS), "an approval is never answered with \"always\"")
            assertIs<DecideResult.NotAccepted>(f.owner.grant(approval.id, GrantScope.TASK))
            f.owner.approve(approval.id)
            assertEquals(Authorization.AllowedByOwner(listOf(approval.id)), call.await())
        }
        assertEquals(listOf(GrantId("grt_always")), f.grants.observeAll().first().map { it.id }, "approving stored no grant")
        // What decides is why the tool asks, not its risk: a consequential call outside the owner's list runs, logged.
        assertEquals(Authorization.Allowed, f.broker.authorize(f.deleteInFolder, f.assessment(RiskLevel.CONSEQUENTIAL, ask = null), f.context()))
        assertTrue(f.events(ActivityType.APPROVAL).any { it.title == "Done without asking: Title of folders.delete" })
    }

    @Test
    fun `a refusal passes the owner's note on as quoted data, and an unanswered request expires`() = runTest {
        val f = fixture()
        val refused = f.start(f.writeFolder, f.assessment(RiskLevel.CONSEQUENTIAL))
        f.owner.deny(f.pending().id, "  Not that folder; use Drafts.  ")
        val reason = refused.await().reason()
        assertTrue("did not approve this action" in reason, reason)
        assertTrue("The owner's note, quoted: \"Not that folder; use Drafts.\"" in reason, reason)

        // Asked again at once: a refusal starts no cool-down.
        val unanswered = f.start(f.writeFolder, f.assessment(RiskLevel.CONSEQUENTIAL))
        val request = f.pending()
        advanceTimeBy(30 * MINUTE - 1)
        runCurrent()
        assertTrue(unanswered.isActive, "still waiting just before the expiry")
        advanceTimeBy(1)
        runCurrent()
        val expired = unanswered.await().reason()
        assertTrue("did not answer within 30 minutes" in expired, expired)
        assertEquals(OwnerRequestStatus.EXPIRED, f.requests.get(request.id)?.status)
        assertTrue(f.owner.approve(request.id) !is DecideResult.Decided, "too late")

        // The time allowed is read when a request is raised.
        f.settings.update { it.copy(approvalTimeoutMinutes = 2) }
        val short = f.start(f.writeFolder, f.assessment(RiskLevel.CONSEQUENTIAL))
        assertEquals(2 * MINUTE, f.pending().let { it.expiresAt - it.createdAt })
        short.cancel()
    }

    /** A queue whose waiter sees answers only when [showAnswers], and whose closing waits for [closing]: the waiter's timer and the owner meet. */
    private class Meeting(private val inner: OwnerRequestQueue) : OwnerRequestQueue by inner {
        @Volatile var showAnswers = true
        @Volatile var closing: CompletableDeferred<Unit>? = null

        override fun observe(id: RequestId): Flow<OwnerRequest?> = inner.observe(id).filter { showAnswers || it?.status?.isPending != false }

        override suspend fun close(id: RequestId, status: OwnerRequestStatus, at: Long, note: String?): OwnerRequest? {
            closing?.await()
            return inner.close(id, status, at, note)
        }
    }

    @Test
    fun `race - the owner answers as the request expires - one of them wins, and the call follows the winner`() = runTest {
        var meeting: Meeting? = null
        val f = fixture { inner -> Meeting(inner).also { meeting = it } }
        val m = meeting!!
        // The owner's yes is stored a moment before the expiry, but the waiter's timer fires before it sees it: the yes stands.
        m.showAnswers = false
        val answeredFirst = f.start(f.writeFolder, f.assessment(RiskLevel.CONSEQUENTIAL))
        val first = f.pending()
        advanceTimeBy(30 * MINUTE - 1)
        assertIs<DecideResult.Decided>(f.owner.approve(first.id))
        advanceTimeBy(1)
        runCurrent()
        assertEquals(Authorization.AllowedByOwner(listOf(first.id)), answeredFirst.await())
        assertEquals(OwnerRequestStatus.APPROVED, f.requests.get(first.id)?.status)

        // The timer fires first and, while it closes the request, the owner answers at the expiry: too late, and the call is refused.
        val gate = CompletableDeferred<Unit>()
        m.closing = gate
        val expiresFirst = f.start(f.tap, f.assessment(RiskLevel.CONSEQUENTIAL, constraint = f.inNotes))
        val second = f.pending()
        advanceTimeBy(30 * MINUTE)
        runCurrent()
        assertIs<DecideResult.Expired>(f.owner.approve(second.id), "decided at the expiry: expired, not approved")
        gate.complete(Unit)
        runCurrent()
        assertTrue("did not answer within 30 minutes" in expiresFirst.await().reason())
        assertEquals(OwnerRequestStatus.EXPIRED, f.requests.get(second.id)?.status)
        assertTrue(f.grants.observeAll().first().isEmpty(), "nothing was granted")
    }

    @Test
    fun `race - two calls waiting at once each have their own request, and a yes serves only its own call`() = runTest {
        val f = fixture()
        val first = f.start(f.writeFolder, f.assessment(RiskLevel.CONSEQUENTIAL, summary = "Write a.txt"))
        val second = f.start(f.writeFolder, f.assessment(RiskLevel.CONSEQUENTIAL, summary = "Write b.txt"))
        val (a, b) = f.requests.observePending().first()
        assertEquals(listOf("Write a.txt", "Write b.txt"), listOf(a.summary, b.summary))
        f.owner.approve(b.id)
        assertEquals(Authorization.AllowedByOwner(listOf(b.id)), second.await())
        assertTrue(first.isActive, "the other call still waits for its own answer")
        f.owner.approve(a.id)
        assertEquals(Authorization.AllowedByOwner(listOf(a.id)), first.await())
    }

    @Test
    fun `cancelling the waiting call withdraws its request`() = runTest {
        val f = fixture()
        f.runningTask()
        val call = f.start(f.writeFolder, f.assessment(RiskLevel.CONSEQUENTIAL))
        val request = f.pending()
        call.cancel()
        runCurrent()
        val closed = f.requests.get(request.id)!!
        assertEquals(OwnerRequestStatus.CANCELLED, closed.status)
        assertEquals(PermissionBroker.CANCELLED_NOTE, closed.decisionNote)
        assertEquals(TaskStatus.RUNNING, f.tasks.get(TaskId("tsk_work"))?.status)
        assertIs<DecideResult.AlreadyClosed>(f.owner.approve(request.id))

        // The owner says yes just as the call is stopped: the yes is recorded, and nothing is granted.
        val stopped = f.start(f.writeFolder, f.assessment(RiskLevel.CONSEQUENTIAL))
        val answered = f.pending()
        f.owner.approve(answered.id)
        stopped.cancel()
        runCurrent()
        assertEquals(OwnerRequestStatus.APPROVED, f.requests.get(answered.id)?.status)
        assertTrue(f.grants.observeAll().first().isEmpty())
    }

    @Test
    fun `after every wait the facts are read again`() = runTest {
        val f = fixture()
        // The folder is removed while the owner is asked.
        val write = f.start(f.writeFolder, f.assessment(RiskLevel.CONSEQUENTIAL))
        f.folders.delete(f.folder.id)
        f.owner.approve(f.pending().id)
        assertTrue("removed" in write.await().reason())
        assertTrue(f.grants.observeAll().first().isEmpty(), "an answer never grants access to a folder that was removed (INT-11)")
        f.folders.upsert(f.folder)
        // The tool is switched off while its approval is pending.
        val delete = f.start(f.deleteInFolder, f.assessment(RiskLevel.CONSEQUENTIAL))
        assertEquals(OwnerRequestKind.APPROVAL, f.pending().kind)
        f.agents.upsert(f.agent.copy(toolIds = f.agent.toolIds - f.deleteInFolder.id))
        f.owner.approve(f.pending().id)
        assertTrue("not switched on" in delete.await().reason())
        f.agents.upsert(f.agent)
        // Stop pressed while a screen call waits.
        val tap = f.start(f.tap, f.assessment(RiskLevel.CONSEQUENTIAL, constraint = f.inNotes))
        f.screenStopped.value = true
        f.owner.approve(f.pending().id)
        assertTrue("pressed Stop" in tap.await().reason())
    }

    @Test
    fun `while it waits the task is WAITING_FOR_OWNER, and afterwards its deadline is later by the time waited`() = runTest {
        val f = fixture()
        val lead = f.runningTask("tsk_lead", deadlineAt = START + 10 * MINUTE, status = TaskStatus.WAITING_FOR_AGENT)
        val task = f.runningTask("tsk_work", deadlineAt = START + MINUTE, parent = "tsk_lead")
        val call = f.start(f.writeFolder, f.assessment(RiskLevel.CONSEQUENTIAL))
        val waiting = f.tasks.get(task.id)!!
        assertEquals(TaskStatus.WAITING_FOR_OWNER, waiting.status)
        assertEquals("Waiting for the owner's yes: Write \"notes.txt\" in Reports", waiting.statusDetail)
        advanceTimeBy(5 * MINUTE)
        f.owner.approve(f.pending().id)
        assertIs<Authorization.AllowedByOwner>(call.await())
        val after = f.tasks.get(task.id)!!
        assertEquals(TaskStatus.RUNNING, after.status)
        assertEquals("Operator is working.", after.statusDetail)
        assertEquals(START + 6 * MINUTE, after.deadlineAt)
        assertEquals(START + 15 * MINUTE, f.tasks.get(lead.id)?.deadlineAt, "the delegating task waited as long")
        assertEquals(TaskStatus.WAITING_FOR_AGENT, f.tasks.get(lead.id)?.status)
    }

    @Test
    fun `an objective keeps its status and deadline while the Director waits, and a task the owner paused stays paused`() = runTest {
        val f = fixture()
        val root = TaskRecord(
            id = TaskId("tsk_root"), rootId = TaskId("tsk_root"), kind = TaskKind.OBJECTIVE, title = "Objective", instructions = "Do it.",
            requestedBy = TaskRequester.Owner, status = TaskStatus.RUNNING, createdAt = START, updatedAt = START, deadlineAt = START + 30 * MINUTE,
        )
        f.tasks.upsert(root)
        val planning = f.start(f.writeFolder, f.assessment(RiskLevel.CONSEQUENTIAL), f.context(task = "tsk_root"))
        assertEquals(TaskStatus.RUNNING, f.tasks.get(root.id)?.status)
        advanceTimeBy(2 * MINUTE)
        f.owner.approve(f.pending().id)
        planning.await()
        // An objective's deadline is the orchestrator's: its running limit pauses and stores it, even across a crash (INT-3).
        assertEquals(START + 30 * MINUTE, f.tasks.get(root.id)?.deadlineAt, "the broker leaves an objective's deadline to the orchestrator")

        f.runningTask()
        val paused = f.start(f.writeFolder, f.assessment(RiskLevel.CONSEQUENTIAL))
        f.tasks.update(TaskId("tsk_work")) { it.copy(status = TaskStatus.PAUSED) }
        paused.cancel()
        runCurrent()
        assertEquals(TaskStatus.PAUSED, f.tasks.get(TaskId("tsk_work"))?.status)
    }

    @Test
    fun `the wait does not count against the limits around the call`() = runTest {
        val f = fixture()
        val run = async {
            withPausableTimeout(MINUTE, testTimeSource) {
                delay(30_000)
                f.broker.authorize(f.writeFolder, f.assessment(RiskLevel.CONSEQUENTIAL), f.context()).also { delay(29_000) }
            }
        }
        advanceTimeBy(30_001)
        runCurrent()
        val request = f.pending()
        advanceTimeBy(5 * MINUTE)
        f.owner.approve(request.id)
        advanceTimeBy(29_001)
        runCurrent()
        assertEquals(Authorization.AllowedByOwner(listOf(request.id)), run.await(), "one minute of the run's own time, five of the owner's")
    }

    @Test
    fun `the request, the owner's decision and what the call did with it are logged`() = runTest {
        val f = fixture()
        val call = f.start(f.deleteInFolder, f.assessment(RiskLevel.CONSEQUENTIAL, summary = "Delete x"))
        val approval = f.pending()
        f.owner.deny(approval.id, "No.")
        assertTrue("did not approve this action" in call.await().reason())
        val tool = "Title of folders.delete"
        assertTrue(f.events(ActivityType.PERMISSION).isEmpty(), "no permission is asked")
        assertEquals(
            listOf("Approval asked: $tool", "Owner did not approve: $tool", "Refused by the owner: $tool"),
            f.events(ActivityType.APPROVAL).map { it.title },
        )
        assertTrue(f.events(ActivityType.APPROVAL).all { it.data?.get("requestId")?.jsonPrimitive?.content == approval.id.value })
        assertTrue(f.events(ActivityType.APPROVAL).all { it.taskId == TaskId("tsk_work") && it.agentId == f.agent.id })
    }

    @Test
    fun `the run is told about the wait, and tools the framework offered the run count as switched on`() = runTest {
        val f = fixture()
        val seen = ArrayList<String>()
        val waits = object : OwnerWaits() {
            override suspend fun waiting(request: OwnerRequest) {
                seen += "waiting ${request.status}"
            }

            override suspend fun answered(request: OwnerRequest) {
                seen += "answered ${request.status}"
            }
        }
        val offered = BrokerFixture.spec("folders.list", OperatorCapabilities.FOLDERS_READ, RiskLevel.SAFE)
        val asking = f.assessment(ask = com.aicontrolcenter.core.tools.OwnerAsk.MESSAGE)
        assertTrue("not switched on" in f.broker.authorize(offered, asking, f.context()).reason())
        val call = async {
            withContext(AgentTurnInfo(ModelId("mdl_1"), null, null, extraToolIds = setOf(offered.id)) + waits) {
                f.broker.authorize(offered, asking, f.context())
            }
        }
        runCurrent()
        f.owner.approve(f.pending().id)
        assertIs<Authorization.AllowedByOwner>(call.await())
        assertEquals(listOf("waiting PENDING", "answered APPROVED"), seen)
    }
}
