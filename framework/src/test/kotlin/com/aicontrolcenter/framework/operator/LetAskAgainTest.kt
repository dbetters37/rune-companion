package com.aicontrolcenter.framework.operator

import com.aicontrolcenter.core.RequestId
import com.aicontrolcenter.core.TaskId
import com.aicontrolcenter.core.operator.OperatorCapabilities
import com.aicontrolcenter.core.operator.OwnerDecision
import com.aicontrolcenter.core.operator.OwnerRequest
import com.aicontrolcenter.core.operator.OwnerRequestKind
import com.aicontrolcenter.core.operator.OwnerRequestStatus
import com.aicontrolcenter.core.operator.OwnerResult
import com.aicontrolcenter.core.tools.Authorization
import com.aicontrolcenter.core.tools.CapabilityConstraint
import com.aicontrolcenter.core.tools.RiskLevel
import com.aicontrolcenter.framework.operator.BrokerFixture.Companion.MINUTE
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Round 2, B2 ("Let it ask again"), after the owner's rule of 5 December 2026: permissions are no longer asked, so a
 * permission the owner refused before that day holds nothing back. The call it was about runs without asking, and
 * "Let it ask again" on the old refusal still works (it gives nothing by itself, and nothing needs it).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LetAskAgainTest {
    @Test
    fun `a permission refused before the rule changed holds nothing back, and letting it ask again still works`() = runTest {
        val f = BrokerFixture(this).setUp()
        val now = f.clock.now()
        val refused = OwnerRequest(
            id = RequestId("req_refused"), kind = OwnerRequestKind.PERMISSION, agentId = f.agent.id, toolId = f.readPage.id,
            capability = OperatorCapabilities.WEB_READ, constraint = CapabilityConstraint.None, risk = RiskLevel.SAFE,
            summary = "Read the web page example.org", createdAt = now - 2 * MINUTE, expiresAt = now + 28 * MINUTE,
            agentName = f.agent.name, toolTitle = f.readPage.title, taskId = TaskId("tsk_work"),
        )
        f.requests.create(refused)
        f.requests.decide(refused.id, OwnerDecision.Deny("not now"), now - MINUTE, com.aicontrolcenter.core.GrantId("grt_unused"))
        assertEquals(OwnerRequestStatus.DENIED, f.requests.get(refused.id)?.status)

        // A minute after the old refusal: no cool-down, no question.
        val read = f.broker.authorize(f.readPage, f.assessment(RiskLevel.SAFE, CapabilityConstraint.None, "Read the web page example.org"), f.context())
        assertEquals(Authorization.Allowed, read)
        assertTrue(f.allRequests().none { it.status == OwnerRequestStatus.PENDING })

        assertIs<OwnerResult.Done<*>>(f.owner.letAskAgain(refused.id))
        assertEquals(
            Authorization.Allowed,
            f.broker.authorize(f.readPage, f.assessment(RiskLevel.SAFE, CapabilityConstraint.None, "Read the web page example.org"), f.context(task = null)),
        )
        assertTrue(f.grants.observeAll().first().isEmpty(), "letting it ask again granted nothing")
    }
}
