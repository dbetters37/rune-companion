package com.aicontrolcenter.framework.agents

import com.aicontrolcenter.core.AgentId
import com.aicontrolcenter.core.Clock
import com.aicontrolcenter.core.agents.AgentActivity
import com.aicontrolcenter.core.agents.AgentProfile
import com.aicontrolcenter.core.ConversationId
import com.aicontrolcenter.core.ModelId
import com.aicontrolcenter.core.TaskId
import com.aicontrolcenter.core.ToolId
import com.aicontrolcenter.core.llm.CallContext
import com.aicontrolcenter.core.llm.ChatChunk
import com.aicontrolcenter.core.llm.ChatMessage
import com.aicontrolcenter.core.llm.ChatRequest
import com.aicontrolcenter.core.llm.ChatResponse
import com.aicontrolcenter.core.llm.ChatRole
import com.aicontrolcenter.core.llm.FinishReason
import com.aicontrolcenter.core.llm.LlmException
import com.aicontrolcenter.core.llm.ModelGateway
import com.aicontrolcenter.core.llm.TokenUsage
import com.aicontrolcenter.core.llm.ToolChoice
import com.aicontrolcenter.core.llm.ToolCallRequest
import com.aicontrolcenter.core.operator.OwnerRequest
import com.aicontrolcenter.core.operator.ScreenOperator
import com.aicontrolcenter.core.registry.AgentStatsLog
import com.aicontrolcenter.core.settings.FrameworkSettings
import com.aicontrolcenter.core.settings.SettingsView
import com.aicontrolcenter.core.tasks.ObjectiveLimits
import com.aicontrolcenter.core.tasks.withPausableTimeout
import com.aicontrolcenter.core.tools.CapabilityConstraint
import com.aicontrolcenter.core.tools.ToolContext
import com.aicontrolcenter.core.tools.ToolRegistry
import com.aicontrolcenter.core.tools.ToolSpec
import com.aicontrolcenter.framework.llm.RecalledMemoriesBlock
import com.aicontrolcenter.framework.llm.TokenEstimator
import com.aicontrolcenter.framework.llm.rethrowIfCancelled
import com.aicontrolcenter.framework.memory.AutoRecall
import com.aicontrolcenter.framework.memory.MemoryReferences
import com.aicontrolcenter.framework.operator.OwnerWaits
import com.aicontrolcenter.framework.orchestration.DataBlock
import com.aicontrolcenter.framework.tools.CutOffCalls
import com.aicontrolcenter.framework.tools.ToolCallEnd
import com.aicontrolcenter.framework.tools.ToolExecution
import com.aicontrolcenter.framework.tools.ToolExecutor
import java.util.IdentityHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.TimeSource
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Runs one turn of one agent: call the model, run the tools it asks for, feed the results
 * back, and repeat until it answers or a limit ends the run.
 *
 * Invariants the rest of the framework relies on:
 *  - The transcript only grows. Messages are sent back to the model exactly as they were
 *    received (including provider data), because providers validate their own earlier output.
 *  - Tool results are stored, handed over and shown as the tool wrote them. The model reads a copy
 *    in which the owner notes' tag name and label are defused (rule 24, [DataBlock.forModel]): made
 *    for every request that sends the result, the conversation's earlier results included, and the
 *    same on every call, so the request prefix does not change.
 *  - Every tool call the model made gets exactly one result message, even when the run is
 *    stopped by a limit, a time-out or cancellation; the result then says that the tool did
 *    not run, or that it was stopped half-way. A transcript with an unanswered call would be
 *    rejected on the next turn.
 *  - Model failures and limits end the run with a result, never with an exception. Only
 *    cancellation of the caller propagates, after what was produced has been handed over.
 *  - Tool results go back to the model as tool messages and nowhere else: they cannot change
 *    limits, the tool list or the system prompt. The tool list changes only when the model opens
 *    one of the agent's own tool families ([ToolMenu]), and then only by appending that family.
 *  - What the owner changes about the agent takes effect within the turn: the agent is read
 *    again before every model call and every tool call. Each call is authorised against the
 *    agent as it is then, so a tool switched off mid-turn is refused; an agent switched off or
 *    deleted mid-turn ends the run as [RunEnd.STOPPED_BY_OWNER].
 *  - Memory text never reaches the system message, and stored conversations never hold it:
 *     - With [recall], memories that relate to the newest owner or task message are looked up
 *       once, as the agent is stored when the turn starts, and put as a delimited data block
 *       ([RecalledMemoriesBlock]) in front of that message's text, in the request only. Recall
 *       never fails a turn, and the block does not change after the first model call. The
 *       record of data leaving the device then says that memories went too.
 *     - memory_search results are handed over for storing as references ([AgentRunResult.produced],
 *       [AgentRunListener.onMessage]); the model reads the result itself for the rest of the turn.
 *       References in [AgentRunRequest.messages] are written out again before the first model
 *       call, as the agent as it is stored then may read memory now ([MemoryReferences]).
 *  - Every tool call runs with an [AgentTurnInfo] in its coroutine context, so tools that record
 *    provenance know the model and conversation of the turn, and with an [OwnerWaits] that shows
 *    a wait for the owner: the agent's activity is WAITING_FOR_APPROVAL and the listener is told
 *    ([AgentRunListener.onWaitingForOwner]), so a chat can show the request.
 *  - The run's time limit is pausable ([withPausableTimeout]): time a tool call spends waiting
 *    for the owner to answer a permission or approval request does not count against it.
 *  - When the run ends after it used a screen tool, the agent's screen-operation indicator is
 *    ended ([ScreenOperator.endSession]), unless another run of the same agent is still going:
 *    that one may be operating an app, and ends the indicator itself when it ends (or the
 *    indicator ends [ScreenOperator.SESSION_IDLE_MS] after the last screen call). A run that never
 *    touched the screen ends nothing.
 *  - While a screen tool's call waits for the owner to answer a request about one app, the
 *    agent's session in that app is held ([ScreenOperator.holdSession], keyed by the request id;
 *    Phase 6, D4, rule 12), from the moment it waits until the call has ended, so the banner and
 *    Stop stay while the owner answers and while the approved action waits for its app to come
 *    back ([com.aicontrolcenter.core.tools.PreparedAction.changedSinceOwnerAnswered]). Every hold
 *    is released when the call ends, however it ends.
 *  - Lean requests (Phase 6, WP15, rule 28): an agent whose tools would take more than
 *    [ToolMenu.THRESHOLD_TOKENS] estimated tokens is offered a [ToolMenu] (its always-on tools
 *    and `tools_open`) instead of every tool; opened families are appended for the rest of the
 *    run. The system prompt and every definition already offered stay byte-identical from call to
 *    call, so providers' prompt caches apply. The menu offers only the agent's own tools and the
 *    run's extra tools, and authorises nothing: every call goes to the tool executor as before.
 *  - Every model call names the run's agent, task, objective and chat ([CallContext]), so the
 *    gateway counts its tokens and cost against them (Phase 6, K8, K11).
 *  - No run has a count of model or tool calls or a time limit of the framework's, for any model
 *    (the owner's decision of 5 December 2026). The stuck-loop guard ends a run whose model makes
 *    the same tool call, or the same short cycle of calls, with the same arguments and gets the same
 *    answers [Repeats.SAME_CALL_IN_A_ROW] times in a row ([RunEnd.STUCK]); the no-progress guard ([NoProgress]) ends one that
 *    gets the same error again and again, or whose rounds of calls bring nothing new; the owner's Stop ends any run. Neither
 *    guard counts work: calls that bring something new never add up to an ending.
 *  - A request may name tool families to offer from the first call ([AgentRunRequest.preOpenFamilies], [ToolMenu.preOpen]).
 *  - With [AgentRunRequest.followUpAnnouncements], a final reply that only announces work or writes a tool call as text gets
 *    ONE follow-up turn telling the model to do it ([Announcements]); it is never taken as the answer the first time.
 *  - A model on this phone ([AgentRunRequest.onPhone]): what would not fit its window is cut in the copy it reads
 *    ([WindowFit]): out-of-date written file texts first, then the oldest tool results, each with a note; the stored
 *    transcript stays whole. Command output that is cut keeps its start and its end ([com.aicontrolcenter.core.operator.HeadTail]).
 *  - A tool call the output limit cut short ([ToolCallRequest.wasCutOff]) is answered with what
 *    happened and how to make it fit; it is never run and never shown as text. Two such calls in a
 *    row end the run as cut off, with no text: what was written before the call is not an answer.
 *
 * A request can narrow a run, never widen it: [AgentRunRequest.limits] sets a model call,
 * tool call or time limit for one run (a task with little time left before a deadline); [AgentRunRequest.extraToolIds] adds tools the framework decided
 * on (the team tools inside an objective's task), authorised like the agent's own; the
 * delegation chain is handed to every tool call; JSON output is requested when asked for.
 *
 * [estimatePromptTokens] does not count recalled memories, which are only known once the turn
 * runs; [AutoRecall] caps their size instead.
 */
class AgentRunner(
    private val gateway: ModelGateway,
    private val tools: ToolRegistry,
    private val executor: ToolExecutor,
    private val agents: AgentStatsLog,
    private val settings: SettingsView,
    private val monitor: DefaultAgentActivityMonitor,
    private val clock: Clock,
    private val prompts: AgentPromptComposer = AgentPromptComposer(),
    /** Null: no automatic recall, as before memory existed. */
    private val recall: AutoRecall? = null,
    /** Measures the run's time limit; tests pass the test scheduler's (`testTimeSource`). */
    private val timeSource: TimeSource = TimeSource.Monotonic,
    /** Ends the agent's "operating" indicator when a run ends, and holds it while a screen action waits; null without screen operation. */
    private val screen: ScreenOperator? = null,
    /** Above this many estimated tokens of tool definitions a run offers a [ToolMenu]; tests may lower it. */
    private val toolMenuThresholdTokens: Int = ToolMenu.THRESHOLD_TOKENS,
) {
    /** How memory tool results are stored and written out again; shared with the chat, which shows them. */
    internal val references = MemoryReferences(tools)

    /** Runs going on now, per agent, so the end of one run never ends the screen indicator of another. */
    private val runningPerAgent = HashMap<AgentId, Int>()

    /**
     * One tool call the framework makes itself for [agent] outside a model's turn (the look-up before a fact check runs
     * `web.search` as the reviewer). It goes through the same executor and permission broker as an agent's own calls, so
     * local-only mode, the owner's rules and the log apply. [extraToolIds] count as switched on for this call, as in a run.
     */
    internal suspend fun runFrameworkCall(
        agent: AgentProfile,
        modelId: ModelId,
        call: ToolCallRequest,
        taskId: TaskId?,
        rootTaskId: TaskId?,
        conversationId: ConversationId?,
        extraToolIds: Set<ToolId>,
    ): ToolExecution {
        val profile = agent.copy(toolIds = agent.toolIds + extraToolIds)
        return withContext(AgentTurnInfo(modelId, null, conversationId, extraToolIds)) {
            executor.execute(call, ToolContext(profile, taskId, rootTaskId, emptyList(), conversationId))
        }
    }

    suspend fun run(request: AgentRunRequest, listener: AgentRunListener = AgentRunListener.NONE): AgentRunResult {
        val limits = settings.get()
        val run = Run(request, listener, limits)
        synchronized(runningPerAgent) { runningPerAgent[request.agent.id] = (runningPerAgent[request.agent.id] ?: 0) + 1 }
        run.activity = monitor.runStarted(request.agent.id, request.activityLabel ?: "Preparing", request.taskId)
        try {
            // No time limit of the framework's for any model (the owner's decision of 5 December 2026): the repeat guard and the
            // owner's Stop end a run that goes nowhere. A caller's own limit (a deadline it has to keep) holds.
            val timeoutMs = request.limits.timeoutMs?.coerceAtLeast(1) ?: ObjectiveLimits.NO_TIME_LIMIT_MS
            val ending = withPausableTimeout(timeoutMs, timeSource) { run.handIn(run.loop()) }
                ?: Ending(RunEnd.TIMED_OUT, "Stopped: the turn reached its time limit of ${describeDuration(timeoutMs)}.")
            run.closeOpenWork(ending.notice ?: "the turn ended")
            return run.result(ending)
        } finally {
            // Reached on every path, including cancellation: nothing produced or counted may be lost.
            withContext(NonCancellable) {
                run.closeOpenWork("the turn was stopped")
                monitor.runEnded(run.activity)
                run.saveStats()
                val last = synchronized(runningPerAgent) {
                    val left = (runningPerAgent[request.agent.id] ?: 1) - 1
                    if (left > 0) runningPerAgent[request.agent.id] = left else runningPerAgent.remove(request.agent.id)
                    left == 0
                }
                if (last && run.usedScreen) {
                    try {
                        screen?.endSession(request.agent.name)
                    } catch (e: Exception) {
                        // Only the indicator depends on it; it ends by itself after a while.
                    }
                }
            }
        }
    }

    /**
     * Roughly how many tokens the first model call of [request] would send: system prompt,
     * conversation and the tool definitions it offers (with a [ToolMenu], the always-on tools,
     * `tools_open` and the families the conversation already used; a family opened later adds
     * its definitions to the calls after it). Lets a caller refuse a conversation that cannot
     * fit the model before anything is sent.
     */
    fun estimatePromptTokens(request: AgentRunRequest): Int {
        val offered = offeredTools(request)
        val menu = menuFor(request, offered)
        val system = ChatMessage.system(prompts.compose(request.agent, offered, menu))
        // A stored memory search result is a reference here; it is counted at the most it can take once written out.
        val referenced = request.messages.sumOf { references.renderedCharsAtMost(it) }
        return TokenEstimator.tokens(listOf(system) + request.messages, menu?.definitions ?: offered.map(::definition)) +
            (referenced + LATIN_CHARS_PER_TOKEN - 1) / LATIN_CHARS_PER_TOKEN
    }

    /**
     * Of [ids], the tools that work only once something outside this app is set up and are not set up now
     * ([com.aicontrolcenter.framework.tools.ToolReadiness]: Termux not installed or not allowed). A task's run leaves them
     * out, as the planning brief does: the definitions cost tokens on every call and a model would only learn by calling.
     */
    suspend fun notReady(ids: Collection<ToolId>): Set<ToolId> =
        ids.filterTo(LinkedHashSet()) { id -> (tools.byId(id) as? com.aicontrolcenter.framework.tools.ToolReadiness)?.readyHere() == false }

    /** As [estimatePromptTokens], with memory search results written out as [AgentRunRequest.agent] reads them now. */
    internal suspend fun estimateRenderedPromptTokens(request: AgentRunRequest): Int =
        estimatePromptTokens(request.copy(messages = references.forAgent(request.messages, request.agent)))

    /**
     * The agent's enabled tools that exist, in a fixed order so that the request prefix is the same on every call. Never the
     * owner's own ([com.aicontrolcenter.framework.tools.OwnerOnlyTools]: emptying the trash).
     */
    private fun offeredTools(request: AgentRunRequest): List<ToolSpec> =
        (request.agent.toolIds + request.extraToolIds).filterNot(com.aicontrolcenter.framework.tools.OwnerOnlyTools::isOwnerOnly)
            .mapNotNull { tools.byId(it)?.spec }.sortedBy { it.functionName }

    /**
     * The menu of a run that offers [offered], with the families the conversation already used
     * open from the first call, or null when every tool is offered at once ([ToolMenu.of]).
     */
    private fun menuFor(request: AgentRunRequest, offered: List<ToolSpec>): ToolMenu? =
        ToolMenu.of(offered, request.extraToolIds, tools, toolMenuThresholdTokens)?.also {
            it.openUsedIn(request.messages)
            it.preOpen(request.preOpenFamilies)
        }

    private fun definition(spec: ToolSpec) = ToolMenu.definition(spec)

    private class Ending(val end: RunEnd, val notice: String?, val error: LlmException? = null, val handedIn: Boolean = false)

    private sealed interface Outcome {
        class Go(val agent: AgentProfile) : Outcome

        class Stop(val ending: Ending) : Outcome
    }

    /** The state of one run. */
    private inner class Run(val request: AgentRunRequest, val listener: AgentRunListener, val limits: FrameworkSettings) {
        /** This run called a screen tool, so it may have started the agent's "operating" indicator. */
        @Volatile var usedScreen = false

        /** This run in the activity monitor: what it reports is its own, apart from the agent's other runs (AND-W2B-1). */
        lateinit var activity: DefaultAgentActivityMonitor.Run

        private val agent = request.agent
        private val offered: List<ToolSpec> = offeredTools(request)

        /** Offers the agent's tools by family when they are many (rule 28); null: every tool on every call, as before. */
        private val menu: ToolMenu? = menuFor(request, offered)
        private val allDefinitions = if (menu == null) offered.map(::definition) else emptyList()
        private val transcript = ArrayList<ChatMessage>().apply {
            add(ChatMessage.system(prompts.compose(agent, offered, menu)))
            addAll(request.messages)
        }
        private val produced = ArrayList<ChatMessage>()
        private var callContext = CallContext(agent.id, request.taskId, request.rootTaskId, request.purpose, request.conversationId)
        // No count of model or tool calls of the framework's (the owner's decision of 5 December 2026); a caller's own count holds.
        private val maxModelCalls = request.limits.maxModelCalls?.coerceAtLeast(1) ?: Int.MAX_VALUE
        private val maxToolCalls = request.limits.maxToolCalls?.coerceAtLeast(0) ?: Int.MAX_VALUE
        private val budget = request.callBudget?.also { it.limits(maxModelCalls, maxToolCalls) }

        private var modelCalls = 0
        private var modelErrors = 0
        private var toolCalls = 0
        private var toolErrors = 0
        private var usage = TokenUsage()
        private var modelName: String? = null
        private var lastText = ""

        /** Automatic recall gave this run memories the owner wrote or brought in ([AgentRunResult.recalledOwnerMemories]). */
        private var recalledOwnerMemories = false

        /** Text of a reply that is still arriving. */
        private val partial = StringBuilder()

        /** Calls of the last assistant message that have no result message yet. */
        private val unanswered = ArrayList<ToolCallRequest>()

        /** The copy of each tool result of the transcript that the model reads ([DataBlock.forModel]), made once per run. */
        private val modelCopies = IdentityHashMap<ChatMessage, ChatMessage>()

        /** The call whose tool is running right now, if any. */
        private var executing: ToolCallRequest? = null

        /** Cuts what the model reads to its window, for a model on this phone that states one; null: nothing is cut. */
        private val windowFit: WindowFit? = request.contextWindow?.takeIf { request.onPhone && it > 0 }?.let { window ->
            WindowFit(window, minOf(request.answerCap ?: agent.generation.maxOutputTokens ?: DEFAULT_REPLY_ROOM, window / 4))
        }

        /** Model calls in a row whose tool call was cut short by the output limit ([ToolCallRequest.wasCutOff]). */
        private var cutCallsInARow = 0

        /** The last tool calls with their results, newest last (the stuck-loop guard, [Repeats]). */
        private val recentCalls = ArrayDeque<String>()

        /** The same error again and again, rounds that bring nothing new ([NoProgress]). */
        private val noProgress = NoProgress()

        /** The one follow-up turn after a reply that only announced work ([Announcements]) was given. */
        private var followedUp = false

        /** One id for every call of this run, so a provider's prompt cache can serve the shared start ([ChatRequest.conversationKey]). */
        private val conversationKey = "run-" + java.util.UUID.randomUUID().toString()

        /** The shortened copies of older tool results a model off this phone reads ([OlderResults]), made once each. */
        private val shortCopies = IdentityHashMap<ChatMessage, ChatMessage>()

        /** The shortened results already noted in [cutReads]. */
        private val notedCuts = java.util.Collections.newSetFromMap(IdentityHashMap<ChatMessage, Boolean>())

        /**
         * The calls (name and arguments, [Repeats.readKey]) whose result the model now reads only shortened: reading one of
         * them again is not going round in circles, the app took the text away ([Repeats]). Each is excused once per run
         * ([excusedReads]), so a model that keeps reading the same pages still meets the guard.
         */
        private val cutReads = HashSet<String>()
        private val excusedReads = HashSet<String>()

        /**
         * A run that ended early hands in what it has: after the stuck-loop guard, a caller's call limit or a tool call cut
         * off at the output limit (with no answer written), one closing call that allows no tool call asks the model to answer now
         * with what it has and to say what is missing. Its answer is the run's text, marked as handed in early, so the work
         * is used and never thrown away. Nothing changes when the closing call fails or writes nothing.
         */
        suspend fun handIn(ending: Ending): Ending {
            val early = ending.end in HAND_IN_ENDS || (ending.end == RunEnd.TRUNCATED && lastText.isBlank())
            if (!early || !request.handInEarly || modelCalls == 0) return ending
            if (current() is Outcome.Stop) return ending
            closeOpenWork(ending.notice ?: "the turn ended early")
            append(ChatMessage.user(closingBrief(ending.notice)), null, null)
            val response = try {
                // Every result whole (it answers from them), the same tool definitions as before with none allowed ([callModel]).
                callModel(offerTools = false)
            } catch (e: LlmException) {
                modelErrors++
                return ending
            }
            // Offered no tools, a call it still made is not run: it is answered as not run, and its text is the answer.
            if (response.message.toolCalls.isNotEmpty()) closeOpenWork("no tool can be called for the closing answer")
            return if (lastText.isBlank()) ending else Ending(ending.end, ending.notice, ending.error, handedIn = true)
        }

        suspend fun loop(): Ending {
            while (true) {
                val chargedModelCalls = budget?.chargedModelCalls ?: 0
                if (modelCalls + chargedModelCalls >= maxModelCalls) {
                    val helpers = if (chargedModelCalls > 0) " and $chargedModelCalls by teammates answering its questions" else ""
                    return Ending(RunEnd.MODEL_CALL_LIMIT, "Stopped after $modelCalls model calls$helpers, the limit set for this turn.")
                }
                val profile = when (val now = current()) {
                    is Outcome.Stop -> return now.ending
                    is Outcome.Go -> now.agent
                }
                if (modelCalls == 0) {
                    renderReferences(profile)
                    recallMemories(profile)
                }
                val response = try {
                    callModel()
                } catch (e: LlmException) {
                    modelErrors++
                    return Ending(RunEnd.FAILED, e.message ?: "The model call failed.", e)
                }
                val calls = response.message.toolCalls
                when {
                    response.finishReason == FinishReason.REFUSED ->
                        return Ending(RunEnd.REFUSED, "The model declined to answer this request.")
                    calls.isNotEmpty() -> {
                        cutCallsInARow = if (calls.any { it.wasCutOff }) cutCallsInARow + 1 else 0
                        // A call the output limit cut short is answered, never run and never shown as text; the model is told.
                        runTools(calls)?.let { return it }
                        if (cutCallsInARow >= CutOffCalls.MAX_IN_A_ROW) {
                            // What it wrote before the call is an announcement, not an answer.
                            lastText = ""
                            return Ending(RunEnd.TRUNCATED, CutOffCalls.NOTICE)
                        }
                    }
                    response.finishReason == FinishReason.LENGTH ->
                        return Ending(RunEnd.TRUNCATED, "The reply was cut off because it reached the model's output limit.")
                    else -> {
                        // An announcement or a tool call written as text is not an answer: ONE turn to do the work.
                        val followUp = if (request.followUpAnnouncements && !followedUp) Announcements.followUp(lastText, functionNames()) else null
                        if (followUp == null) return Ending(RunEnd.COMPLETED, null)
                        followedUp = true
                        append(ChatMessage.user(followUp), null, null)
                    }
                }
            }
        }

        private suspend fun callModel(offerTools: Boolean = true): ChatResponse {
            modelCalls++
            budget?.ownModelCall()
            partial.setLength(0)
            report("Waiting for the model")
            listener.onModelCall(modelCalls)
            // The closing call off this phone ([handIn]) keeps the run's tool definitions and allows none of them: the request
            // starts as every call before it did (a provider's cache serves that start, and a conversation that holds tool
            // calls keeps its tools, as some providers require), and the model cannot call a tool. On this phone none are sent.
            val definitions = menu?.definitions ?: allDefinitions
            val offeredNow = if (offerTools || !request.onPhone) definitions else emptyList()
            val messages = transcript.map(::forModel).let { copies ->
                // On this phone what does not fit the window is cut ([WindowFit]); elsewhere older tool results are shortened,
                // except on the first call of a run (work carried from an earlier run that it is told to build on) and on the
                // closing call (it answers from what it already found).
                windowFit?.fit(copies, offeredNow) ?: when {
                    request.onPhone || !offerTools || modelCalls == 1 -> copies
                    else -> OlderResults.shorten(copies, shortCopies).also { noteCuts() }
                }
            }
            val chatRequest = ChatRequest(
                messages = messages, tools = offeredNow, toolChoice = if (offerTools) ToolChoice.AUTO else ToolChoice.NONE,
                temperature = agent.generation.temperature, maxOutputTokens = agent.generation.maxOutputTokens,
                jsonOutput = request.jsonOutput, conversationKey = conversationKey,
            )
            var completed: ChatResponse? = null
            var reasoning = false
            gateway.chatStream(request.modelId, chatRequest, callContext).collect { chunk ->
                when (chunk) {
                    is ChatChunk.Text -> {
                        if (partial.isEmpty()) report("Writing a reply")
                        partial.append(chunk.delta)
                        listener.onTextDelta(chunk.delta)
                    }
                    is ChatChunk.Reasoning -> {
                        if (!reasoning && partial.isEmpty()) report("Thinking")
                        reasoning = true
                        listener.onReasoningDelta(chunk.delta)
                    }
                    is ChatChunk.ToolCall -> Unit
                    is ChatChunk.Completed -> completed = chunk.response
                }
            }
            val response = completed ?: throw LlmException.MalformedResponse("The model's reply ended without a result.")
            partial.setLength(0)
            response.usage?.let { usage += it }
            modelName = response.modelName.ifBlank { modelName }
            lastText = response.message.text
            unanswered += response.message.toolCalls
            append(response.message, response.modelName.ifBlank { null }, response.usage)
            return response
        }

        /** Notes the calls whose results [OlderResults] shortened since the last call, for the stuck-loop guard ([cutReads]). */
        private fun noteCuts() {
            for (message in shortCopies.keys) {
                if (!notedCuts.add(message)) continue
                val id = message.toolResult?.callId ?: continue
                val call = transcript.asReversed().asSequence().flatMap { it.toolCalls.asSequence() }.firstOrNull { it.id == id } ?: continue
                cutReads += Repeats.readKey(call.name, call.arguments.toString())
            }
        }

        /**
         * [message] as the model reads it: a tool result with the owner notes' words defused (rule 24); any other message
         * as it is. Every request sends every earlier result this way, also those of earlier turns.
         */
        private fun forModel(message: ChatMessage): ChatMessage {
            val result = message.toolResult?.takeIf { message.role == ChatRole.TOOL } ?: return message
            return modelCopies.getOrPut(message) {
                val copy = DataBlock.forModel(result.content)
                if (copy == result.content) message else message.copy(toolResult = result.copy(content = copy))
            }
        }

        /**
         * Writes the stored memory search results of the conversation out again, as [profile]
         * may read memory now. Runs before the first model call, so nothing has been sent yet.
         * Never fails the turn: what cannot be read is shown as no longer available.
         */
        private suspend fun renderReferences(profile: AgentProfile) {
            // Nothing has joined the transcript yet: it is the system prompt and the request's messages.
            val rendered = references.forAgent(request.messages, profile)
            for (i in rendered.indices) transcript[1 + i] = rendered[i]
        }

        /**
         * Puts the memories recalled for [profile] in front of the text of the newest owner or
         * task message, in the request only: the stored conversation keeps the message as the
         * owner wrote it. Runs before the first model call, so nothing has been sent yet and the
         * transcript still only grows from the model's point of view. The block's text has the
         * owner notes' words defused (rule 24, [DataBlock.neutralise]): it shares its message with a
         * brief, whose notes section only the app writes (wave-2a residual verification, NEW-RECALL).
         */
        private suspend fun recallMemories(profile: AgentProfile) {
            val recall = recall ?: return
            if (!profile.memory.autoRecall || profile.memory.recallLimit <= 0) return
            val newest = transcript.indexOfLast { it.role == ChatRole.USER }
            if (newest < 0) return
            report("Recalling memories")
            val recalled = recall.recall(profile, request.messages, request.taskId, request.rootTaskId) ?: return
            val section = RecalledMemoriesBlock.mapContent(recalled.section, DataBlock::neutralise)
            transcript[newest] = RecalledMemoriesBlock.prepend(transcript[newest], section)
            if (com.aicontrolcenter.framework.orchestration.PrivateWork.ownerMemories(recalled.memories)) recalledOwnerMemories = true
            val count = recalled.memories.size
            val memories = if (count == 1) "1 recalled memory" else "$count recalled memories"
            callContext = callContext.copy(purpose = "${request.purpose}, with $memories")
        }

        /**
         * The agent as it is stored now, or the ending of a run whose agent the owner switched
         * off or deleted. Its tool list and settings are what the next call is authorised against.
         */
        private suspend fun current(): Outcome {
            val now = agents.get(agent.id)
                ?: return Outcome.Stop(Ending(RunEnd.STOPPED_BY_OWNER, "Stopped: ${agent.name} was deleted while it was working."))
            if (!now.enabled) return Outcome.Stop(Ending(RunEnd.STOPPED_BY_OWNER, "Stopped: ${now.name} was switched off while it was working."))
            // Tools the framework offers for this run are authorised as the agent's own; everything else is as stored now.
            return Outcome.Go(if (request.extraToolIds.isEmpty()) now else now.copy(toolIds = now.toolIds + request.extraToolIds))
        }

        /** Runs the calls in order. Returns an ending when the tool budget ran out, or the agent was stopped, before all of them ran. */
        private suspend fun runTools(calls: List<ToolCallRequest>): Ending? {
            // This round's calls with their results, for the no-progress guard ([NoProgress.round]).
            val roundKeys = ArrayList<String>(calls.size)
            var excusedInRound = false
            // The same error from several calls of one round counts once ([NoProgress.startRound]).
            noProgress.startRound()
            for (call in calls) {
                // Opening a family of the menu is not a tool call: it acts on nothing and counts against no tool limit.
                val opening = menu?.answers(call) == true
                val chargedToolCalls = budget?.chargedToolCalls ?: 0
                if (!opening && toolCalls + chargedToolCalls >= maxToolCalls) {
                    val helpers = if (chargedToolCalls > 0) " and $chargedToolCalls by teammates answering its questions" else ""
                    return Ending(RunEnd.TOOL_CALL_LIMIT, "Stopped after $toolCalls tool calls$helpers, the limit set for this turn.")
                }
                val profile = when (val now = current()) {
                    is Outcome.Stop -> return now.ending
                    is Outcome.Go -> now.agent
                }
                if (opening) {
                    openFamily(call, checkNotNull(menu))
                    continue
                }
                val spec = tools.byFunctionName(call.name)?.spec
                if (spec?.id?.value?.startsWith(SCREEN_TOOL_PREFIX) == true) usedScreen = true
                report("Running tool: ${spec?.title ?: call.name.take(MAX_TOOL_NAME_SHOWN)}")
                listener.onToolStarted(call, spec)
                toolCalls++
                budget?.ownToolCall()
                executing = call
                val turn = AgentTurnInfo(request.modelId, modelName, request.conversationId, request.extraToolIds)
                val waits = Waits(spec?.title ?: call.name.take(MAX_TOOL_NAME_SHOWN), screenTool = spec?.id?.value?.startsWith(SCREEN_TOOL_PREFIX) == true)
                val execution = try {
                    withContext(turn + waits) {
                        executor.execute(call, ToolContext(profile, request.taskId, request.rootTaskId, request.delegationChain, request.conversationId))
                    }
                } finally {
                    // The hold covered the owner's answer, the action's wait for its app and the action itself (D4).
                    waits.releaseHolds()
                }
                // A tool of a family the menu has not opened yet ran as usual (the executor decided it); its family is offered from now on.
                menu?.openFamilyOf(call.name)
                executing = null
                if (!execution.outcome.ok) toolErrors++
                unanswered.remove(call)
                // The tool's own text; the model reads it with the owner notes' words defused ([forModel], rule 24).
                val result = ChatMessage.toolResult(call.id, call.name, execution.outcome.content, isError = !execution.outcome.ok, refusal = execution.outcome.refusal)
                // The model reads the result itself for the rest of the turn; a memory search result is stored as a reference.
                val stored = references.storedForm(execution)?.let { ChatMessage.toolResult(call.id, call.name, it, isError = false) } ?: result
                append(result, null, null, stored)
                listener.onToolFinished(execution)
                // The stuck-loop guard, for every model (no count or time limit ends a run any more): the same call, or the
                // same short cycle of calls, with the same arguments and answered the same way, again and again is a loop,
                // and the run ends with it ([Repeats]).
                // Reading again a result the app shortened is not going round: it is excused once per call ([cutReads]).
                // The no-progress guard: the same error again and again, whatever changed in between ([NoProgress]).
                if (!execution.outcome.ok) noProgress.failed(call.name, execution.outcome.content)?.let { return Ending(RunEnd.STUCK, it) }
                val readKey = Repeats.readKey(call.name, call.arguments.toString())
                if (cutReads.remove(readKey) && excusedReads.add(readKey)) {
                    excusedInRound = true
                    continue
                }
                val key = Repeats.key(call.name, call.arguments.toString(), execution.outcome.content)
                roundKeys += key
                recentCalls.addLast(key)
                while (recentCalls.size > Repeats.WINDOW) recentCalls.removeFirst()
                Repeats.cycle(recentCalls)?.let { length -> return Ending(RunEnd.STUCK, Repeats.notice(length)) }
            }
            // A round that repeats an earlier one, with nothing new since, is no progress ([NoProgress.round]).
            if (roundKeys.isNotEmpty() || excusedInRound) {
                noProgress.round(lastText, roundKeys, excusedInRound)?.let { return Ending(RunEnd.STUCK, it) }
            }
            return null
        }

        /** The function names this run offers or can open, for telling a tool call written as text from prose ([Announcements]). */
        private fun functionNames(): List<String> = offered.map { it.functionName }

        /**
         * Leaves the transcript in a state the next turn can build on: a reply that was still
         * arriving is kept as far as it got, and every call still waiting for its tool gets a
         * result saying why it did not run. A tool that was stopped while running is reported
         * as interrupted rather than as not run: the model must not assume that nothing
         * happened. Does nothing when nothing is open.
         */
        suspend fun closeOpenWork(reason: String) {
            if (partial.isNotBlank()) {
                lastText = partial.toString()
                partial.setLength(0)
                append(ChatMessage.assistant(lastText), modelName, null)
            }
            val open = unanswered.toList()
            val interrupted = executing
            unanswered.clear()
            executing = null
            for (call in open) {
                val explanation = if (call === interrupted) {
                    "This tool was stopped before it finished, so whether it had any effect is unknown. Reason: $reason"
                } else {
                    "This tool was not run: $reason"
                }
                append(ChatMessage.toolResult(call.id, call.name, explanation, isError = true), null, null)
            }
        }

        /** [message] joins the transcript the model reads; [stored], the form to keep, is what is handed over. */
        private suspend fun append(message: ChatMessage, modelName: String?, usage: TokenUsage?, stored: ChatMessage = message) {
            transcript += message
            produced += stored
            listener.onMessage(stored, modelName.takeIf { stored.role == ChatRole.ASSISTANT }, usage)
        }

        private fun report(detail: String, activity: AgentActivity = AgentActivity.WORKING) =
            monitor.report(this.activity, activity, request.activityLabel?.let { "$it · $detail" } ?: detail, request.taskId)

        /**
         * Answers a `tools_open` call from the menu: the family's tools are offered from the next
         * model call on. Nothing is run, asked or stored but the answer in the transcript.
         */
        private suspend fun openFamily(call: ToolCallRequest, menu: ToolMenu) {
            listener.onToolStarted(call, ToolMenu.SPEC)
            val outcome = menu.open(call)
            unanswered.remove(call)
            append(ChatMessage.toolResult(call.id, call.name, outcome.content, isError = !outcome.ok), null, null)
            listener.onToolFinished(ToolExecution(call, ToolMenu.SPEC, outcome, if (outcome.ok) ToolCallEnd.OK else ToolCallEnd.REJECTED, 0))
        }

        /**
         * Shows a tool call's wait for the owner as the agent's activity and tells the listener.
         * For a screen tool's request about one app ([screenTool]), it also holds the agent's
         * session in that app until [releaseHolds] (D4).
         */
        private inner class Waits(private val tool: String, private val screenTool: Boolean) : OwnerWaits() {
            /** The ids of the holds this call took, released when it ends. */
            private val holds = CopyOnWriteArrayList<String>()

            override suspend fun waiting(request: OwnerRequest) {
                val app = request.constraint as? CapabilityConstraint.App
                if (screenTool && app != null && screen != null) {
                    val holdId = request.id.value
                    try {
                        screen.holdSession(holdId, agent.name, app.packageName)
                        holds.addIfAbsent(holdId)
                    } catch (e: Exception) {
                        // Only the banner depends on it; the wait itself goes on.
                        rethrowIfCancelled(e)
                    }
                }
                report("Waiting for your answer: $tool", AgentActivity.WAITING_FOR_APPROVAL)
                listener.onWaitingForOwner(request)
            }

            /** Ends every hold this call took; not suspending, so it also runs while the run is being cancelled. */
            fun releaseHolds() {
                for (holdId in holds) {
                    try {
                        screen?.releaseSession(holdId)
                    } catch (e: Exception) {
                        // The device ends a hold with Stop, and its session ends by itself after a while.
                    }
                }
                holds.clear()
            }

            override suspend fun answered(request: OwnerRequest) {
                report("Running tool: $tool")
                listener.onOwnerAnswered(request)
            }
        }

        fun result(ending: Ending) = AgentRunResult(
            ending.end, lastText, ending.notice, ending.error, produced.toList(), usage, modelCalls, toolCalls, modelName, ending.handedIn,
            recalledOwnerMemories,
        )

        suspend fun saveStats() {
            val now = clock.now()
            agents.updateStats(agent.id) {
                it.copy(
                    modelCalls = it.modelCalls + modelCalls, modelErrors = it.modelErrors + modelErrors,
                    toolCalls = it.toolCalls + toolCalls, toolErrors = it.toolErrors + toolErrors,
                    inputTokens = it.inputTokens + usage.inputTokens, outputTokens = it.outputTokens + usage.outputTokens,
                    lastActiveAt = now,
                )
            }
        }
    }

    /** "90 seconds", "1 minute", "15 minutes": a time limit in words. */
    private fun describeDuration(ms: Long): String {
        val seconds = (ms + 999) / 1000
        return when {
            seconds < 120 -> if (seconds == 1L) "1 second" else "$seconds seconds"
            else -> "${seconds / 60} minutes"
        }
    }

    private companion object {
        const val MAX_TOOL_NAME_SHOWN = 40

        /** The screen tools' ids start with this; a run that called one ends the indicator when it ends. */
        const val SCREEN_TOOL_PREFIX = "screen."
        const val LATIN_CHARS_PER_TOKEN = 4

        /** Room kept for the reply when neither the model nor the agent states an output limit, as the chat keeps it. */
        const val DEFAULT_REPLY_ROOM = 512

        /** The endings after which a run hands in what it has ([Run.handIn]). */
        val HAND_IN_ENDS = setOf(RunEnd.STUCK, RunEnd.MODEL_CALL_LIMIT, RunEnd.TOOL_CALL_LIMIT)

        /** The closing call's message: the framework's own words, with the marker that names it. */
        fun closingBrief(why: String?): String = buildString {
            append(com.aicontrolcenter.framework.orchestration.OrchestrationProtocol.CLOSE).append('\n')
            append("Your work was stopped early")
            if (!why.isNullOrBlank()) append(": ").append(why.trim().take(300))
            append('\n')
            append("No tool can be called now. Answer now with the best result you can give from what you already have in this ")
            append("conversation: the result itself, then one short line on what is missing or unchecked. Do not start over.")
        }
    }

    /**
     * Older tool results, shortened in what a model off this phone reads (the token saver, 5 December 2026, narrowed after
     * its review): the results of the model's last [KEEP_ROUNDS] rounds of calls are always sent whole; older results are
     * shortened only once all the tool results of the request pass [ROOM] characters, the oldest first and only as many as
     * it takes to get back under it. A shortened result keeps its first [KEPT] characters and a marker; command and console
     * output keeps [KEPT] characters from its start and its end instead ([com.aicontrolcenter.core.operator.HeadTail]): a
     * traceback ends with the real error. Once the results and the written text of older calls together pass [ROOM], the
     * written text of older calls that a later call to the same file replaced ([OlderWrites]) is put as a stub first: it
     * is out of date. The stored
     * transcript, the task's record and what the owner sees keep every result whole. A result is shortened once and then
     * sent the same way on every later call, so only the newest part of the request changes and a provider's cache still
     * serves everything before it. The runner sends every result whole on the first call of a run and on its closing call.
     */
    internal object OlderResults {
        /** A result at most this long is never shortened. */
        const val LONG = 1_500
        const val KEPT = 600

        /** The results of this many of the latest rounds of calls are always whole. */
        const val KEEP_ROUNDS = 3

        /** Older results are shortened only while the tool results of a request take more than this many characters. */
        const val ROOM = 30_000

        fun marker(omitted: Int): String =
            "\n[Shortened by the app to save room: $omitted more characters of this earlier result are not repeated here. " +
                "The full text is kept in the task's record; use the tool again if you need it.]"

        fun shorten(messages: List<ChatMessage>, copies: MutableMap<ChatMessage, ChatMessage>): List<ChatMessage> {
            val rounds = messages.indices.filter { messages[it].role == ChatRole.ASSISTANT && messages[it].toolCalls.isNotEmpty() }
            // Results before the start of the last KEEP_ROUNDS rounds are older; none are while there are fewer rounds.
            val recentFrom = if (rounds.size <= KEEP_ROUNDS) 0 else rounds[rounds.size - KEEP_ROUNDS]
            val out = messages.map { copies[it] ?: it }.toMutableList()
            var size = out.sumOf { if (it.role == ChatRole.TOOL) it.toolResult?.content?.length ?: 0 else 0 }
            val outdated = OlderWrites.superseded(out, recentFrom)
            if (outdated.isNotEmpty()) {
                val written = outdated.keys.sumOf { i -> out[i].toolCalls.sumOf { if (OlderWrites.isWrite(it)) it.arguments.toString().length else 0 } }
                if (size + written > ROOM) {
                    for ((index, ids) in outdated) {
                        val copy = OlderWrites.stub(out[index], ids) ?: continue
                        copies[messages[index]] = copy
                        out[index] = copy
                    }
                }
            }
            for (index in 0 until recentFrom) {
                if (size <= ROOM) break
                val message = messages[index]
                val result = message.toolResult
                if (message.role != ChatRole.TOOL || result == null || result.content.length <= LONG || message in copies) continue
                val kept = if (CommandOutput.looksLike(result.toolName, result.content)) {
                    com.aicontrolcenter.core.operator.HeadTail.cut(result.content, KEPT)
                } else {
                    result.content.take(KEPT)
                }
                val copy = message.copy(toolResult = result.copy(content = kept + marker(result.content.length - kept.length)))
                copies[message] = copy
                out[index] = copy
                size -= result.content.length - copy.toolResult!!.content.length
            }
            return out
        }
    }

    /** The repeat guard of a run on a model on this phone (no time limit holds there). */
    /**
     * The stuck-loop guard. A run ends ([RunEnd.STUCK]) when its last calls are one block of 1 to [MAX_CYCLE] calls
     * repeated [SAME_CALL_IN_A_ROW] times, each call with the same arguments and the same answer as the one it repeats:
     * the same call 3 times in a row, or a cycle such as read, tap "Next" (nothing changes), read, tap "Next"… A
     * series that moves on (each page read differently) is not a cycle. The number a screen read gives its snapshot
     * ("snapshot 41", "snapshot": 41) changes with every read even when nothing else does, so it is left out of the key.
     */
    internal object Repeats {
        /** The same block of calls, answered the same way, this many times in a row ends the run. */
        const val SAME_CALL_IN_A_ROW = 3

        /** The longest cycle looked for, in calls. */
        const val MAX_CYCLE = 5

        /** How many calls are remembered: enough for the longest cycle, repeated. */
        const val WINDOW = SAME_CALL_IN_A_ROW * MAX_CYCLE

        /** Kept for the one-call case, as before. */
        const val NOTICE = "Stopped because it was going round in circles: it made the same tool call $SAME_CALL_IN_A_ROW times in a row and got the same answer each time."

        private val SNAPSHOT = Regex("(\"?snapshot\"?\\s*[:=]?\\s*)\\d+", RegexOption.IGNORE_CASE)

        /** What a call reads: its name and arguments, without the snapshot numbers of screen reads ([OlderResults]). */
        fun readKey(name: String, arguments: String): String = name + '\u0000' + SNAPSHOT.replace(arguments, "$1#")

        /** The key of one call: its name, arguments and answer, without the snapshot numbers of screen reads. */
        fun key(name: String, arguments: String, answer: String): String =
            name + '\u0000' + SNAPSHOT.replace(arguments, "$1#") + '\u0000' + SNAPSHOT.replace(answer, "$1#")

        /** The length of the block the end of [calls] repeats [SAME_CALL_IN_A_ROW] times, or null when there is none. */
        fun cycle(calls: List<String>): Int? {
            for (length in 1..MAX_CYCLE) {
                val needed = length * SAME_CALL_IN_A_ROW
                if (calls.size < needed) return null
                val tail = calls.subList(calls.size - needed, calls.size)
                if (tail.indices.all { tail[it] == tail[it % length] }) return length
            }
            return null
        }

        /** What the owner and the model are told when a cycle of [length] calls ended the run. */
        fun notice(length: Int): String =
            if (length == 1) NOTICE
            else "Stopped because it was going round in circles: it repeated the same $length tool calls $SAME_CALL_IN_A_ROW times in a row " +
                "and got the same answers each time."
    }
}
