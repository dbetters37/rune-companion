package com.aicontrolcenter.framework.operator

import com.aicontrolcenter.core.GrantId
import com.aicontrolcenter.core.RequestId
import com.aicontrolcenter.core.TaskId
import com.aicontrolcenter.core.ToolId
import com.aicontrolcenter.core.activity.ActivityType
import com.aicontrolcenter.core.operator.AskResult
import com.aicontrolcenter.core.operator.DecideResult
import com.aicontrolcenter.core.operator.GrantQuery
import com.aicontrolcenter.core.operator.GrantScope
import com.aicontrolcenter.core.operator.OperatorCapabilities
import com.aicontrolcenter.core.operator.OwnerDecision
import com.aicontrolcenter.core.operator.OwnerRequest
import com.aicontrolcenter.core.operator.OwnerRequestKind
import com.aicontrolcenter.core.operator.OwnerRequestRepository
import com.aicontrolcenter.core.operator.OwnerRequestStatus
import com.aicontrolcenter.core.operator.OwnerResult
import com.aicontrolcenter.core.tools.Authorization
import com.aicontrolcenter.core.tools.CapabilityConstraint
import com.aicontrolcenter.core.tools.RiskLevel
import com.aicontrolcenter.core.tasks.TaskStatus
import com.aicontrolcenter.framework.operator.BrokerFixture.Companion.MINUTE
import com.aicontrolcenter.testkit.FakeSharedFolders
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Review 5 fixes on the life of a question to the owner: who still waits for it (INT-2, INT-4),
 * an answer that covers another question (INT-5), withdrawals that close what they are about
 * (INT-11), and no asking again right after a refusal (R4).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RequestLifecycleTest {
    private suspend fun TestScope.fixture() = BrokerFixture(this).setUp()

    private fun Authorization.reason(): String = assertIs<Authorization.Denied>(this).reason

    /** A call that waits for the owner's yes (it would send a message to a person). */
    private val asking = RiskLevel.CONSEQUENTIAL

    /**
     * A request as an earlier run of the app left it: pending in the store, with no waiter in this process. With
     * [stillAsked], an approval for a call that is still one of the owner's cases (a tap on "Send"), which start-up
     * withdraws rather than closing as allowed.
     */
    private suspend fun BrokerFixture.leftByEarlierRun(kind: OwnerRequestKind = OwnerRequestKind.APPROVAL, stillAsked: Boolean = false): OwnerRequest {
        val now = clock.now()
        val request = OwnerRequest(
            id = RequestId("req_dead"), kind = kind, agentId = agent.id, toolId = deleteInFolder.id, capability = OperatorCapabilities.FOLDERS_WRITE,
            constraint = inFolder, risk = RiskLevel.CONSEQUENTIAL, summary = "Delete \"old.txt\" in Reports", createdAt = now - MINUTE,
            expiresAt = now + 4 * 60 * MINUTE, agentName = agent.name, toolTitle = deleteInFolder.title, taskId = TaskId("tsk_work"),
        ).let {
            if (!stillAsked) it
            else it.copy(toolId = tap.id, capability = OperatorCapabilities.SCREEN_OPERATE, constraint = CapabilityConstraint.None, summary = "Tap \"Send\" in \"Messages\"", toolTitle = tap.title)
        }
        requests.create(request)
        return request
    }

    // ---- INT-2: a request whose waiter is gone can never be answered ----

    @Test
    fun `a request left pending by an earlier run is not offered, and answering it closes it as no longer waiting`() = runTest {
        val f = fixture()
        val dead = f.leftByEarlierRun()
        assertTrue(f.owner.pending.first().isEmpty(), "the owner is not shown a question nothing waits for")

        val answered = assertIs<DecideResult.AlreadyClosed>(f.owner.approve(dead.id), "an approval of it is never recorded")
        assertEquals(OwnerRequestStatus.CANCELLED, answered.request.status)
        assertEquals(DefaultOwnerRequests.NOT_WAITING_NOTE, answered.request.decisionNote)
        assertEquals(OwnerRequestStatus.CANCELLED, f.requests.get(dead.id)?.status)
        assertTrue(f.log.all.none { it.title.startsWith("Owner approved") }, "no approval is logged")
        val logged = f.log.all.single { it.title.startsWith("Request closed, not answered") }
        assertEquals(dead.id.value, logged.data?.get("requestId")?.jsonPrimitive?.content)
    }

    @Test
    fun `the approval screen's check closes a request nothing waits for, and leaves a live one open`() = runTest {
        val f = fixture()
        val dead = f.leftByEarlierRun()
        val closed = f.owner.closeIfAbandoned(dead.id)
        assertEquals(OwnerRequestStatus.CANCELLED, closed?.status)
        assertEquals(DefaultOwnerRequests.NOT_WAITING_NOTE, closed?.decisionNote)

        val live = f.start(f.writeFolder, f.assessment(asking))
        val request = f.pending()
        assertEquals(OwnerRequestStatus.PENDING, f.owner.closeIfAbandoned(request.id)?.status)
        assertEquals(listOf(request.id), f.owner.pending.first().map { it.id })
        f.owner.approve(request.id)
        assertEquals(Authorization.AllowedByOwner(listOf(request.id)), live.await())
        assertTrue(f.waiters.waiting.value.isEmpty(), "the waiter is gone once its request is closed")
        assertNull(f.owner.closeIfAbandoned(RequestId("req_missing")))
    }

    // ---- INT-4: start-up withdraws only what nothing waits for ----

    @Test
    fun `start-up withdraws the requests of an earlier run, never one a live call raised before start-up finished`() = runTest {
        val f = fixture()
        val dead = f.leftByEarlierRun(stillAsked = true)
        val fresh = f.start(f.writeFolder, f.assessment(asking))
        val live = f.requests.observePending().first().single { it.id != dead.id }
        val hooks = OperatorTaskHooks(f.requests, f.grants, f.waiters, f.activity, f.clock)

        assertEquals(listOf(dead.id), hooks.startUp().map { it.id })
        assertEquals(OwnerRequestStatus.CANCELLED, f.requests.get(dead.id)?.status)
        assertEquals(OperatorTaskHooks.STOPPED_NOTE, f.requests.get(dead.id)?.decisionNote)
        assertEquals(OwnerRequestStatus.PENDING, f.requests.get(live.id)?.status, "the call that raised it still waits")
        f.owner.approve(live.id)
        assertEquals(Authorization.AllowedByOwner(listOf(live.id)), fresh.await())
        // INT-8: the withdrawal is logged on its own, with its request id and whose it was.
        val logged = f.log.all.single { it.title.startsWith("Request withdrawn at start-up") }
        assertEquals(dead.id.value, logged.data?.get("requestId")?.jsonPrimitive?.content)
        assertEquals(f.agent.id, logged.agentId)
        assertEquals(dead.taskId, logged.taskId)
    }

    @Test
    fun `a pending permission question from before 5 December 2026 is closed as allowed at start-up, not withdrawn`() = runTest {
        val f = fixture()
        val old = f.leftByEarlierRun(OwnerRequestKind.PERMISSION)
        val hooks = OperatorTaskHooks(f.requests, f.grants, f.waiters, f.activity, f.clock)

        assertEquals(listOf(old.id), hooks.startUp().map { it.id })
        assertEquals(OwnerRequestStatus.APPROVED, f.requests.get(old.id)?.status)
        assertEquals(OperatorTaskHooks.NO_LONGER_NEEDED_NOTE, f.requests.get(old.id)?.decisionNote)
        val logged = f.log.all.single { it.title.startsWith("Closed as allowed, no longer asked") }
        assertEquals(old.id.value, logged.data?.get("requestId")?.jsonPrimitive?.content)
        assertTrue(f.grants.observeAll().first().isEmpty(), "closing it grants nothing: nothing needs a grant any more")
    }

    @Test
    fun `a task that ends withdraws an agent's own ask left from an earlier version, logged with its request id`() = runTest {
        val f = fixture()
        val now = f.clock.now()
        val ask = OwnerRequest(
            id = RequestId("req_ask"), kind = OwnerRequestKind.PERMISSION, agentId = f.agent.id, toolId = null, capability = OperatorCapabilities.WEB_READ,
            constraint = CapabilityConstraint.None, risk = RiskLevel.SAFE, summary = "Read web pages", createdAt = now, expiresAt = now + 30 * MINUTE,
            agentName = f.agent.name, taskId = TaskId("tsk_work"), rootId = TaskId("tsk_root"),
        )
        f.requests.create(ask)
        val task = f.runningTask().copy(status = TaskStatus.CANCELLED)
        val hooks = OperatorTaskHooks(f.requests, f.grants, f.waiters, f.activity, f.clock)

        hooks.taskEnded(task)

        assertEquals(OwnerRequestStatus.CANCELLED, f.requests.get(ask.id)?.status)
        // INT-8: its own entry, naming the request, the agent and the task; the summary lists the ids too.
        val logged = f.log.all.single { it.title.startsWith("Request withdrawn, its task ended") }
        assertEquals(ask.id.value, logged.data?.get("requestId")?.jsonPrimitive?.content)
        assertEquals(f.agent.id, logged.agentId)
        assertEquals(task.id, logged.taskId)
        assertEquals(task.rootId, logged.rootTaskId)
        val summary = f.log.all.single { it.title.startsWith("Task permissions ended") }
        assertEquals(listOf(ask.id.value), summary.data?.get("requestIds")?.jsonArray?.map { it.jsonPrimitive.content })
    }

    @Test
    fun `an agent's own ask for a permission raises nothing - agents have every permission their tools need`() = runTest {
        val f = fixture()
        val requester = DefaultCapabilityRequester(f.facts, f.requests, f.grants, f.waiters, f.activity, f.ids, f.clock)
        assertEquals(AskResult.AlreadyGranted, requester.ask(f.context(task = "tsk_work"), OperatorCapabilities.WEB_READ, CapabilityConstraint.None, "To read reviews."))
        assertEquals(AskResult.AlreadyGranted, requester.ask(f.context(), OperatorCapabilities.FOLDERS_WRITE, f.inFolder, "To tidy the reports."))
        assertTrue(f.allRequests().isEmpty())
    }

    // ---- INT-11: withdrawing closes the related requests, and an answer never gives back what was withdrawn ----

    @Test
    fun `withdrawing an app closes its pending requests, and a later action in it is asked about again`() = runTest {
        val f = fixture()
        val apps = DefaultOwnerOperatorApps(f.apps, f.grants, { f.protectedPackages }, f.requests, f.activity, f.clock)
        val tap = f.start(f.tap, f.assessment(asking, f.inNotes, "Tap \"Send\" in Notes"))
        val request = f.pending()

        assertTrue(apps.withdraw(f.app.packageName))
        runCurrent()
        val closed = f.requests.get(request.id)!!
        assertEquals(OwnerRequestStatus.CANCELLED, closed.status)
        assertEquals("You withdrew Notes from screen control, so this was not done.", closed.decisionNote)
        assertTrue("withdrew Notes" in tap.await().reason())
        assertIs<DecideResult.AlreadyClosed>(f.owner.approve(request.id))

        assertIs<OwnerResult.Done<*>>(apps.authorise(f.app.packageName, f.app.label, f.app.signingCertSha256))
        val later = f.start(f.tap, f.assessment(asking, f.inNotes, "Tap \"Send\" in Notes"), f.context(task = "tsk_other"))
        assertTrue(later.isActive, "a later tap that sends asks the owner again")
        assertEquals(1, f.requests.observePending().first().size)
        later.cancel()
    }

    @Test
    fun `an answer that races a withdrawal never allows the action in the withdrawn app or folder`() = runTest {
        val f = fixture()
        val tap = f.start(f.tap, f.assessment(asking, f.inNotes, "Tap \"Send\" in Notes"))
        val tapRequest = f.pending()
        // Withdrawn straight in the store, as if the owner's withdrawal had not reached the requests yet.
        f.apps.delete(f.app.packageName)
        val refused = assertIs<DecideResult.AlreadyClosed>(f.owner.approve(tapRequest.id))
        assertEquals(OwnerRequestStatus.CANCELLED, refused.request.status)
        assertTrue("no longer authorised for screen control" in refused.request.decisionNote!!, refused.request.decisionNote)
        assertIs<Authorization.Denied>(tap.await())

        val write = f.start(f.writeFolder, f.assessment(asking))
        val writeRequest = f.pending()
        f.folders.delete(f.folder.id)
        val gone = assertIs<DecideResult.AlreadyClosed>(f.owner.approve(writeRequest.id))
        assertEquals("The folder was removed, so this was not allowed.", gone.request.decisionNote)
        assertIs<Authorization.Denied>(write.await())
    }

    @Test
    fun `removing a folder and Stop each close the requests about them`() = runTest {
        val f = fixture()
        val gateway = FakeSharedFolders(f.folders)
        val folders = DefaultOwnerFolders(gateway, f.folders, f.grants, f.requests, f.activity, f.ids, f.clock)
        val hooks = OperatorTaskHooks(f.requests, f.grants, f.waiters, f.activity, f.clock)

        // A folder: its question goes with it.
        val write = f.start(f.writeFolder, f.assessment(asking))
        assertTrue(folders.remove(f.folder.id))
        assertEquals("You removed the folder \"Reports\", so this was not done.", f.requests.observeRecent(1).first().single().decisionNote)
        assertIs<Authorization.Denied>(write.await())

        // Stop on screen control.
        val tap = f.start(f.tap, f.assessment(asking, f.inNotes, "Tap \"Send\" in Notes"))
        val tapRequest = f.pending()
        f.screenStopped.value = true
        assertEquals(listOf(tapRequest.id), hooks.screenStopped().map { it.id })
        assertEquals(OperatorTaskHooks.SCREEN_STOPPED_NOTE, f.requests.get(tapRequest.id)?.decisionNote)
        assertIs<Authorization.Denied>(tap.await())
        assertTrue(f.requests.observePending().first().isEmpty())
        assertEquals(2, f.log.all.count { it.title.startsWith("Request withdrawn, ") && it.data?.get("requestId") != null })
    }

    @Test
    fun `authorising a different app under the same name withdraws the questions about the old one`() = runTest {
        val f = fixture()
        val apps = DefaultOwnerOperatorApps(f.apps, f.grants, { f.protectedPackages }, f.requests, f.activity, f.clock)
        val tap = f.start(f.tap, f.assessment(asking, f.inNotes, "Tap \"Send\" in Notes"))
        val request = f.pending()

        // Same package, another signing certificate: not the app the question was about.
        assertIs<OwnerResult.Done<*>>(apps.authorise(f.app.packageName, f.app.label, "cd".repeat(32)))
        runCurrent()
        val closed = f.requests.get(request.id)!!
        assertEquals(OwnerRequestStatus.CANCELLED, closed.status)
        assertTrue("different app" in closed.decisionNote!!, closed.decisionNote)
        assertIs<Authorization.Denied>(tap.await())
        assertIs<DecideResult.AlreadyClosed>(f.owner.approve(request.id))

        // Authorising the very same app again withdraws nothing.
        val again = f.start(f.tap, f.assessment(asking, f.inNotes, "Tap \"Send\" in Notes"))
        assertIs<OwnerResult.Done<*>>(apps.authorise(f.app.packageName, f.app.label, "cd".repeat(32)))
        runCurrent()
        assertTrue(again.isActive)
        assertEquals(OwnerRequestStatus.PENDING, f.pending().status)
        again.cancel()
    }

    // ---- a refusal starts no cool-down ----

    @Test
    fun `an approval refused does not stop the next action from being put to the owner at once`() = runTest {
        val f = fixture()
        val first = f.start(f.deleteInFolder, f.assessment(asking, summary = "Send \"a.txt\""))
        f.owner.deny(f.pending().id)
        assertIs<Authorization.Denied>(first.await())
        val same = f.start(f.deleteInFolder, f.assessment(asking, summary = "Send \"a.txt\""))
        assertEquals(ToolId("folders.delete"), f.pending().toolId, "the same action is asked about again, at once")
        same.cancel()
        runCurrent()
        val second = f.start(f.deleteInFolder, f.assessment(asking, summary = "Send \"b.txt\""))
        assertEquals(ToolId("folders.delete"), f.pending().toolId, "each such action is its own question")
        second.cancel()
        assertTrue(f.log.all.none { it.title.startsWith("Not asked again") })
    }
}
