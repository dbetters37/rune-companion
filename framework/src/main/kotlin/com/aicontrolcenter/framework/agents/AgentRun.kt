package com.aicontrolcenter.framework.agents

import com.aicontrolcenter.core.AgentId
import com.aicontrolcenter.core.ConversationId
import com.aicontrolcenter.core.ModelId
import com.aicontrolcenter.core.TaskId
import com.aicontrolcenter.core.ToolId
import com.aicontrolcenter.core.agents.AgentProfile
import com.aicontrolcenter.core.llm.ChatMessage
import com.aicontrolcenter.core.llm.LlmException
import com.aicontrolcenter.core.llm.TokenUsage
import com.aicontrolcenter.core.llm.ToolCallRequest
import com.aicontrolcenter.core.operator.OwnerRequest
import com.aicontrolcenter.core.tools.ToolSpec
import com.aicontrolcenter.framework.tools.ToolExecution

/** One turn for an agent to work on. */
data class AgentRunRequest(
    val agent: AgentProfile,
    /** The model to think with; the caller has already resolved availability and fallbacks. */
    val modelId: ModelId,
    /**
     * The conversation so far, ending with the message to answer, as stored. Without a system
     * message: the runner writes it. Stored memory_search results (references) are written out
     * by the runner as the agent may read memory when the run starts.
     */
    val messages: List<ChatMessage>,
    val taskId: TaskId? = null,
    val rootTaskId: TaskId? = null,
    /** What is being sent, in words, for the record of data leaving the device. */
    val purpose: String = "prompt and conversation",
    /** The chat this turn belongs to, if any; recorded as provenance of what the agent saves to memory. */
    val conversationId: ConversationId? = null,
    /** Agents that delegated down to the task of this run, outermost first; handed to every tool call. */
    val delegationChain: List<AgentId> = emptyList(),
    /**
     * Tools offered for this run on top of the agent's own, decided by the framework, never by
     * content: the orchestrator offers the team tools inside an objective's task as the agent's
     * delegation policy allows. They are authorised like the agent's own tools.
     */
    val extraToolIds: Set<ToolId> = emptySet(),
    /** Ask the model for one JSON object as its reply. Set only for models that support it. */
    val jsonOutput: Boolean = false,
    /** Lower limits than the framework-wide ones for this run. */
    val limits: RunLimits = RunLimits(),
    /**
     * What the activity monitor shows while this run works, e.g. "Task: Compare apps". The
     * runner's own step ("Waiting for the model") is added after it. Null shows the step alone.
     */
    val activityLabel: String? = null,
    /**
     * The task's call budget, shared with the sub-runs made for it (a teammate answering one of
     * its questions): what those used counts against this run's model and tool call limits
     * before its next call. Null: the run counts only its own calls.
     */
    val callBudget: TaskCallBudget? = null,
    /**
     * The model runs on this phone (`OnPhoneModels.isOnPhone`; the caller knows the model's provider). Such a model is
     * slow, not stuck, and its window is small and known: the run's time limit is the owner's on-phone task limit instead
     * of the general one, and what would not fit [contextWindow] is cut to fit instead of failing the call ([WindowFit]).
     */
    val onPhone: Boolean = false,
    /** How much the model can keep in mind at once, in tokens, as the registry states it; null when it states none. */
    val contextWindow: Int? = null,
    /** The most tokens the model writes in one answer, as the registry states it; null when it states none. */
    val answerCap: Int? = null,
    /**
     * A run that ends early (the stuck-loop guard, a caller's call limit, a tool call cut off at the output limit) makes
     * one closing model call without tools, so the model hands in what it has ([AgentRunResult.handedIn]) instead of the
     * work being thrown away. False for a caller that wants no extra call.
     */
    val handInEarly: Boolean = true,
    /**
     * Tool families to offer from the first call when the run offers a [ToolMenu] ([ToolMenu.preOpen]): those the task's
     * own words clearly need ([ToolMenu.familiesNeededBy]), so the first call is not spent opening them. Ignored without a
     * menu and for families the agent does not have.
     */
    val preOpenFamilies: List<String> = emptyList(),
    /**
     * An answer that only announces work ("I will now save it…") or writes a tool call as text, given while tools were
     * offered, is not taken as the answer: the model gets ONE follow-up turn telling it to do the work with its tools
     * ([Announcements]). For a task's work; off for chats and for steps that only answer from their brief.
     */
    val followUpAnnouncements: Boolean = false,
)

/**
 * Limits for one run that are lower than the framework's settings: a short sub-run, or a task
 * with less time left before its deadline. Null keeps the framework limit; a value above the
 * framework limit has no effect, so a run can never be given more than the owner allowed.
 */
data class RunLimits(
    val maxModelCalls: Int? = null,
    val maxToolCalls: Int? = null,
    val timeoutMs: Long? = null,
)

/**
 * The model and tool calls one task's run may make, shared with the runs made on its behalf.
 * The run sets the limits it works under and counts its own calls; a sub-run made for the task
 * (a teammate answering its question) is given at most what is [remainingModelCalls] and
 * [remainingToolCalls], and what it used is [charge]d here, so the task's limits hold for the
 * task as a whole. Safe to use from several coroutines.
 */
class TaskCallBudget {
    @Volatile
    var maxModelCalls: Int = Int.MAX_VALUE
        private set

    @Volatile
    var maxToolCalls: Int = Int.MAX_VALUE
        private set

    private val own = java.util.concurrent.atomic.AtomicIntegerArray(2)
    private val charged = java.util.concurrent.atomic.AtomicIntegerArray(2)

    /** Model calls used: the run's own and those charged by sub-runs. */
    val modelCalls: Int get() = own[0] + charged[0]
    val toolCalls: Int get() = own[1] + charged[1]
    val chargedModelCalls: Int get() = charged[0]
    val chargedToolCalls: Int get() = charged[1]
    val remainingModelCalls: Int get() = (maxModelCalls - modelCalls).coerceAtLeast(0)
    val remainingToolCalls: Int get() = (maxToolCalls - toolCalls).coerceAtLeast(0)

    /** Adds what a sub-run for this task used. */
    fun charge(modelCalls: Int, toolCalls: Int) {
        charged.addAndGet(0, modelCalls.coerceAtLeast(0))
        charged.addAndGet(1, toolCalls.coerceAtLeast(0))
    }

    internal fun limits(maxModelCalls: Int, maxToolCalls: Int) {
        this.maxModelCalls = maxModelCalls
        this.maxToolCalls = maxToolCalls
    }

    internal fun ownModelCall() {
        own.incrementAndGet(0)
    }

    internal fun ownToolCall() {
        own.incrementAndGet(1)
    }
}

/** Why a run stopped. */
enum class RunEnd {
    /** The model gave its answer. */
    COMPLETED,

    /** The answer was cut off at the model's output limit; what there is of it is returned. */
    TRUNCATED,

    /** The provider declined or filtered the reply. */
    REFUSED,
    /** A model-call limit the caller set for this run ([RunLimits.maxModelCalls]); the framework sets none. */
    MODEL_CALL_LIMIT,

    /** A tool-call limit the caller set for this run ([RunLimits.maxToolCalls]); the framework sets none. */
    TOOL_CALL_LIMIT,
    TIMED_OUT,

    /**
     * The stuck-loop guard: the same tool call with the same arguments got the same answer 3 times in a row; or the
     * no-progress guard ([NoProgress]): the same error again and again, or rounds of calls that bring nothing new.
     */
    STUCK,

    /** A model call failed; see [AgentRunResult.error]. */
    FAILED,

    /**
     * The owner stopped the agent: it was switched off or deleted while the turn was running.
     * The run ends at the next model or tool call; [AgentRunResult.notice] says which it was.
     */
    STOPPED_BY_OWNER,
}

data class AgentRunResult(
    val end: RunEnd,
    /** The agent's last words: the answer when [end] is COMPLETED, otherwise whatever it had written. May be empty. */
    val text: String,
    /** For every ending but COMPLETED: one sentence for the owner saying what happened. */
    val notice: String?,
    val error: LlmException?,
    /**
     * Every message this run added to the conversation, in order: assistant messages and tool
     * results, in the form to store. A memory_search result is a reference (the query and the
     * ids it showed, no memory text), which [AgentRunner] writes out again from current memory
     * when it is in [AgentRunRequest.messages] of a later run.
     */
    val produced: List<ChatMessage>,
    val usage: TokenUsage,
    val modelCalls: Int,
    val toolCalls: Int,
    /** The model that answered last, as the provider reported it. */
    val modelName: String?,
    /**
     * The run ended early ([end] says why) and the model then handed in what it had in one closing call without tools:
     * [text] is that answer, a partial result to use (never to throw away and redo from scratch).
     */
    val handedIn: Boolean = false,
    /**
     * Automatic recall gave this run memories the owner wrote or brought in (a share, a folder pick-up): its answer may
     * carry the owner's private material ([com.aicontrolcenter.framework.orchestration.PrivateWork]).
     */
    val recalledOwnerMemories: Boolean = false,
)

/**
 * Follows a run as it happens. Called from the run's own coroutine, in order; a slow listener
 * slows the run down. After cancellation, calls that record what was produced still arrive.
 */
interface AgentRunListener {
    /** Model call number [number] (1 is the first) is about to be made. */
    suspend fun onModelCall(number: Int) {}

    suspend fun onTextDelta(delta: String) {}

    suspend fun onReasoningDelta(delta: String) {}

    /**
     * A message joined the conversation: a complete assistant message, an assistant message
     * cut short because the run was stopped mid-reply, or a tool result. [modelName] and
     * [usage] are set for complete assistant messages. It comes in the form to store, as in
     * [AgentRunResult.produced]: a memory_search result is a reference, not memory text.
     */
    suspend fun onMessage(message: ChatMessage, modelName: String?, usage: TokenUsage?) {}

    /** [spec] is null when the model asked for a tool that does not exist. */
    suspend fun onToolStarted(call: ToolCallRequest, spec: ToolSpec?) {}

    suspend fun onToolFinished(execution: ToolExecution) {}

    /**
     * The tool call that started last now waits for the owner to answer [request] (a permission
     * or an approval). The run is paused until [onOwnerAnswered]; stopping it withdraws the request.
     */
    suspend fun onWaitingForOwner(request: OwnerRequest) {}

    /** The wait for [request] is over: answered, expired or withdrawn ([request] as it ended). Also called while the run is being stopped. */
    suspend fun onOwnerAnswered(request: OwnerRequest) {}

    companion object {
        val NONE = object : AgentRunListener {}
    }
}
