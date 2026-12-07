package com.aicontrolcenter.framework.orchestration

import com.aicontrolcenter.core.AgentId
import com.aicontrolcenter.core.ConversationId
import com.aicontrolcenter.core.ModelId
import com.aicontrolcenter.core.ProviderId
import com.aicontrolcenter.core.ToolId
import com.aicontrolcenter.core.agents.AgentAvailability
import com.aicontrolcenter.core.agents.AgentProfile
import com.aicontrolcenter.core.agents.UnavailableReason
import com.aicontrolcenter.core.llm.ChatMessage
import com.aicontrolcenter.core.llm.LlmException
import com.aicontrolcenter.core.localbrain.OnPhoneModels
import com.aicontrolcenter.core.registry.Locality
import com.aicontrolcenter.core.registry.RegistryDirectory
import com.aicontrolcenter.core.registry.effectiveLocality
import com.aicontrolcenter.core.tasks.TaskKind
import com.aicontrolcenter.core.tasks.TaskRecord
import com.aicontrolcenter.core.tasks.TaskUsage
import com.aicontrolcenter.core.llm.TokenUsage
import com.aicontrolcenter.framework.agents.AgentRunListener
import com.aicontrolcenter.framework.agents.AgentRunRequest
import com.aicontrolcenter.framework.agents.AgentRunner
import com.aicontrolcenter.framework.agents.RunEnd
import com.aicontrolcenter.framework.agents.RunLimits
import com.aicontrolcenter.framework.agents.TaskCallBudget
import com.aicontrolcenter.framework.memory.MemoryTools
import com.aicontrolcenter.framework.operator.PermissionRequestTool
import com.aicontrolcenter.framework.tools.ToolExecution

/** Whether an agent can take a step now, with what it would run on. */
internal sealed interface Readiness {
    data class Ready(
        val agent: AgentProfile,
        val modelId: ModelId,
        val modelName: String,
        val providerName: String,
        /** Its prompts are sent off this device. Shown on the task, so the owner sees where the work goes. */
        val leavesDevice: Boolean,
        val jsonCapable: Boolean,
        /** The model's context window in tokens, when it states one. */
        val contextWindow: Int? = null,
        /** The provider the model is on, for the status line of a wait after its call failed in a way that passes. */
        val provider: ProviderSide? = null,
        /**
         * The model runs on this phone ([OnPhoneModels.isOnPhone]): the rules for small, slow models hold for this step
         * (no tools on calls that only answer, short briefs, the on-phone time limit, a conversation cut to its window).
         */
        val onPhone: Boolean = false,
        /** The most tokens the model writes in one answer, when it states it. */
        val answerCap: Int? = null,
    ) : Readiness {
        /** Where this agent's work goes, in words for the task's status line. */
        val destination: String
            get() = if (leavesDevice) "using $modelName; its prompts go to $providerName, off this device" else "using $modelName on this device"
    }

    /**
     * [transient]: the agent's provider is only not answering ([com.aicontrolcenter.core.agents.UnavailableReason.isTransient]),
     * which passes by itself: the work waits for it ([provider] names it) instead of failing or moving to an agent
     * farther from the phone (rule 25). Every other reason is the owner's to fix.
     */
    data class NotReady(
        val reason: String,
        val transient: Boolean = false,
        val provider: ProviderSide? = null,
        /** Only Local-only mode stops it: its model would send data off the phone. The objective pauses and says so once. */
        val localOnly: Boolean = false,
    ) : Readiness

    /** The provider an agent's primary model is on, for a wait's status line and its re-check. */
    data class ProviderSide(val id: ProviderId, val name: String, val locality: Locality)
}

internal enum class StepEnd { SUCCESS, FAILED, TIMED_OUT }

/** How one agent run for a task ended. */
internal data class StepResult(
    val end: StepEnd,
    /** The answer (on success), or whatever the agent had written. */
    val text: String,
    /** A sentence on why the run did not succeed. */
    val failure: String?,
    /** Set when a per-task model or tool call limit ended the run, with the runner's notice. */
    val limitHit: String?,
    val usage: TaskUsage,
    /** What the run added to the conversation, for a follow-up run (the planning retry) to build on. */
    val produced: List<ChatMessage>,
    val modelName: String?,
    /** Why the model call that ended the run failed, when one did (Phase 6: a daily limit pauses, provider trouble waits). */
    val error: LlmException? = null,
    /**
     * The run was stopped early and handed in what it had ([com.aicontrolcenter.framework.agents.AgentRunResult.handedIn]):
     * why it stopped. The result is used, marked as partial, never thrown away.
     */
    val handedInEarly: String? = null,
) {
    val ok: Boolean get() = end == StepEnd.SUCCESS
}

/**
 * Runs one agent for one step of an objective: the work on a task, a review, the plan, the
 * synthesis, an answer to a teammate. The brief is stored in the task's conversation, the run
 * is recorded there as it happens, and the run's ending becomes a [StepResult]; nothing here
 * throws except cancellation. A run ended by a per-task limit is reported as a limit reached.
 */
internal class StepRunner(
    private val runner: AgentRunner,
    private val directory: RegistryDirectory,
    private val transcripts: TaskTranscripts,
    private val journal: ObjectiveJournal,
    /**
     * Adds what a run used before it was cancelled to its task (bench p11, P11-6: a Coder task cancelled at the cap made 8
     * model calls and its record said 0). A run that returns is accounted by its caller from [StepResult.usage].
     */
    private val cancelledUsage: suspend (TaskRecord, TaskUsage) -> Unit = { _, _ -> },
) {
    /** The objectives whose runs were given the owner's memories by automatic recall ([PrivateWork]). */
    val recalledOwnerMemories = RecalledOwnerMemories()

    suspend fun prepare(agentId: AgentId): Readiness {
        val snapshot = directory.snapshot()
        val entry = snapshot.agentsById[agentId] ?: return Readiness.NotReady("the agent no longer exists")
        return when (val availability = entry.availability) {
            is AgentAvailability.Disabled -> Readiness.NotReady("${entry.profile.name} is switched off")
            is AgentAvailability.Unavailable -> {
                // The primary model's provider: the one the reason is about (a fallback is never farther, rule 25).
                val provider = entry.profile.modelId?.let { snapshot.modelsById[it] }?.let { snapshot.provider(it) }
                Readiness.NotReady(
                    "${entry.profile.name} cannot run right now. ${availability.detail}",
                    transient = availability.reason.isTransient && provider != null,
                    provider = provider?.let { Readiness.ProviderSide(it.id, it.name, it.effectiveLocality) },
                    localOnly = availability.reason == UnavailableReason.BLOCKED_BY_LOCAL_ONLY_MODE,
                )
            }
            is AgentAvailability.Ready -> {
                val model = snapshot.modelsById[availability.modelId]
                    ?: return Readiness.NotReady("the model of ${entry.profile.name} is no longer registered")
                val provider = snapshot.provider(model)
                Readiness.Ready(
                    agent = entry.profile, modelId = model.id, modelName = model.displayName,
                    providerName = provider?.name ?: "its provider",
                    leavesDevice = provider?.effectiveLocality?.leavesDevice ?: false,
                    jsonCapable = model.capabilities.jsonOutput,
                    contextWindow = model.capabilities.contextWindow?.takeIf { it > 0 },
                    provider = provider?.let { Readiness.ProviderSide(it.id, it.name, it.effectiveLocality) },
                    onPhone = OnPhoneModels.isOnPhone(provider),
                    answerCap = model.capabilities.maxOutputTokens?.takeIf { it > 0 },
                )
            }
        }
    }

    suspend fun run(
        ready: Readiness.Ready,
        task: TaskRecord,
        /** Where the run is recorded; null records nothing (a short answer to a teammate, kept in the messages instead). */
        conversationId: ConversationId?,
        prompt: String,
        history: List<ChatMessage> = emptyList(),
        json: Boolean = false,
        limits: RunLimits = RunLimits(),
        extraTools: Set<ToolId> = emptySet(),
        label: String = "Task: ${task.title}",
        purpose: String = "task brief and results of other agents",
        /** Called after every tool call of the run. */
        onTool: suspend (ToolExecution) -> Unit = {},
        /** The task's call budget, shared with the runs made on its behalf; see [TaskCallBudget]. */
        callBudget: TaskCallBudget? = null,
        /**
         * False for an objective whose options allow no screens (a routine without the tick, F12): the screen tools are
         * not offered at all, which saves their definitions on every call. The broker refuses them anyway.
         */
        screens: Boolean = true,
        /**
         * False for a step that only answers from its brief (a plan, a review, the Director's decision, the final
         * document) when its model runs on this phone ([offersTools]): no tool is offered, which saves their
         * definitions on the call and leaves a small model nothing to call instead of answering.
         */
        tools: Boolean = true,
        /**
         * True where what an agent saves to memory is wanted: an objective whose owner ticked "save knowledge". Elsewhere
         * `memory_save` is not offered on an objective's steps, which saves its definition on every call.
         */
        memorySave: Boolean = false,
        /** False for a teammate's one-call answer: its asker reads why it could not answer; it is not the task's limit. */
        reportLimits: Boolean = true,
        /** False: no closing call when the run ends early ([AgentRunRequest.handInEarly]). */
        handInEarly: Boolean = true,
    ): StepResult {
        conversationId?.let { transcripts.user(it, prompt) }
        val agent = offered(ready.agent, screens, tools, memorySave).let { offered ->
            // Termux that is not set up is not offered (package C's hook; the planning brief says the same).
            val unready = runner.notReady(offered.toolIds)
            if (unready.isEmpty()) offered else offered.copy(toolIds = offered.toolIds - unready)
        }
        // A task's work: the tool families its own words clearly need are offered from the first call, and a reply that
        // only announces the work gets one turn to do it (WP-B). Steps that only answer from their brief offer no tools.
        val work = tools && task.kind == TaskKind.WORK
        val request = AgentRunRequest(
            agent = agent, modelId = ready.modelId, messages = history + ChatMessage.user(prompt),
            taskId = task.id, rootTaskId = task.rootId, purpose = purpose, conversationId = conversationId,
            delegationChain = task.delegationChain, extraToolIds = if (tools) extraTools else emptySet(),
            // Only where the model supports it: the request asks, the briefs say it in words as well.
            jsonOutput = json && ready.jsonCapable, limits = limits, activityLabel = label, callBudget = callBudget,
            onPhone = ready.onPhone, contextWindow = ready.contextWindow, answerCap = ready.answerCap, handInEarly = handInEarly,
            preOpenFamilies = if (work) neededFamilies(task) else emptyList(), followUpAnnouncements = work,
        )
        val recorder = conversationId?.let(transcripts::recorder)
        // What the run has used so far, as the runner counts it (a call when it starts, its tokens when it answers, a tool
        // call when it runs): what the task is charged if the run is cancelled before it returns.
        var sofar = TaskUsage()
        val listener = object : AgentRunListener {
            override suspend fun onModelCall(number: Int) {
                sofar = sofar.copy(modelCalls = sofar.modelCalls + 1)
            }

            override suspend fun onMessage(message: ChatMessage, modelName: String?, usage: TokenUsage?) {
                usage?.let { sofar = sofar.copy(inputTokens = sofar.inputTokens + it.inputTokens, outputTokens = sofar.outputTokens + it.outputTokens) }
                recorder?.onMessage(message, modelName, usage)
            }

            override suspend fun onToolStarted(call: com.aicontrolcenter.core.llm.ToolCallRequest, spec: com.aicontrolcenter.core.tools.ToolSpec?) {
                if (spec != com.aicontrolcenter.framework.agents.ToolMenu.SPEC) sofar = sofar.copy(toolCalls = sofar.toolCalls + 1)
            }

            override suspend fun onToolFinished(execution: ToolExecution) = onTool(execution)
        }
        val run = try {
            runner.run(request, listener)
        } catch (e: kotlinx.coroutines.CancellationException) {
            if (sofar != TaskUsage()) kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { runCatching { cancelledUsage(task, sofar) } }
            throw e
        }
        if (run.recalledOwnerMemories) recalledOwnerMemories.add(task.rootId)
        val usage = TaskUsage(run.modelCalls, run.toolCalls, run.usage.inputTokens, run.usage.outputTokens)
        val text = run.text.trim()
        fun failed(end: StepEnd, why: String, limit: String? = null) =
            StepResult(end, text, why, limit, usage, run.produced, run.modelName, run.error.takeIf { run.end == RunEnd.FAILED })
        val result = when (run.end) {
            RunEnd.COMPLETED ->
                if (text.isEmpty()) failed(StepEnd.FAILED, "${ready.agent.name} returned an empty answer.")
                else StepResult(StepEnd.SUCCESS, text, null, null, usage, run.produced, run.modelName)
            RunEnd.TRUNCATED ->
                if (run.handedIn && text.isNotEmpty()) handedIn(text, run.notice ?: "The answer was cut off.", usage, run)
                else if (text.isEmpty()) failed(StepEnd.FAILED, run.notice ?: "The answer was cut off.")
                else StepResult(StepEnd.SUCCESS, "$text\n\n[$TRUNCATED_NOTE]", null, null, usage, run.produced, run.modelName)
            RunEnd.TIMED_OUT -> failed(StepEnd.TIMED_OUT, run.notice ?: "The task ran out of time.")
            // Stopped early, it handed in what it had: the result is used, marked as partial, and the stop is still reported.
            RunEnd.MODEL_CALL_LIMIT, RunEnd.TOOL_CALL_LIMIT, RunEnd.STUCK ->
                if (run.handedIn && text.isNotEmpty()) handedIn(text, run.notice ?: "A limit stopped the task.", usage, run)
                else failed(StepEnd.FAILED, run.notice ?: "A limit stopped the task.", run.notice)
            RunEnd.FAILED -> failed(StepEnd.FAILED, "${ready.agent.name} could not work: ${run.notice ?: "the model call failed."}")
            RunEnd.REFUSED, RunEnd.STOPPED_BY_OWNER -> failed(StepEnd.FAILED, run.notice ?: "The run was stopped.")
        }
        val failure = result.failure
        if (failure != null && conversationId != null) transcripts.note(conversationId, failure)
        result.handedInEarly?.let { why -> conversationId?.let { transcripts.note(it, "$HANDED_IN_NOTE $why") } }
        // A per-task limit (model calls, tool calls, time) ended the run: the owner sees it as a limit, whatever the step was.
        val limit = result.limitHit ?: failure?.takeIf { result.end == StepEnd.TIMED_OUT }
            ?: result.handedInEarly?.let { "$it $USED_WHAT_IT_HAD" }
        if (reportLimits) limit?.let { journal.limitReached(task.rootId, task, "\"${task.title}\": $it") }
        return result
    }

    /**
     * One tool call the app makes for [ready]'s agent in [task] (the look-up before a fact check), through the same
     * executor and broker as the agent's own calls ([AgentRunner.runFrameworkCall]). Nothing is switched on for it: the
     * agent's own tool list, as the owner set it, decides. The call's result goes into the task's transcript like any other.
     */
    suspend fun frameworkCall(
        ready: Readiness.Ready,
        task: TaskRecord,
        conversationId: ConversationId?,
        call: com.aicontrolcenter.core.llm.ToolCallRequest,
    ): ToolExecution {
        val execution = runner.runFrameworkCall(ready.agent, ready.modelId, call, task.id, task.rootId, conversationId, emptySet())
        conversationId?.let(transcripts::recorder)?.let { recorder ->
            recorder.onMessage(ChatMessage.assistant("", listOf(call)), null, null)
            recorder.onMessage(ChatMessage.toolResult(call.id, call.name, execution.outcome.content, isError = !execution.outcome.ok), null, null)
        }
        return execution
    }

    /** A run that was stopped early and then handed in [text]: a success, its result marked as partial with [why]. */
    private fun handedIn(text: String, why: String, usage: TaskUsage, run: com.aicontrolcenter.framework.agents.AgentRunResult) =
        StepResult(StepEnd.SUCCESS, "$text\n\n[$HANDED_IN_NOTE $why]", null, null, usage, run.produced, run.modelName, handedInEarly = why)

    /**
     * How many tokens a brief for [ready] may take: the model's context window (or
     * [TextBudget.DEFAULT_CONTEXT_TOKENS] when it states none), less the room for the reply as the
     * chat keeps it, the system prompt, the tool definitions and [history]; and of that four
     * fifths, so tool results and the estimate's error still fit. Never more than
     * [TextBudget.MAX_BRIEF_TOKENS]: the brief is also stored in the task's transcript.
     */
    fun briefBudget(
        ready: Readiness.Ready,
        extraTools: Set<ToolId> = emptySet(),
        history: List<ChatMessage> = emptyList(),
        /** As for [run]: a step that offers no tools has their room for its brief. */
        tools: Boolean = true,
    ): Int {
        val window = ready.contextWindow ?: TextBudget.DEFAULT_CONTEXT_TOKENS
        // A model on this phone writes up to its stated answer cap whatever the agent asks for: the room kept is that cap.
        val reply = if (ready.onPhone) ready.answerCap ?: ready.agent.generation.maxOutputTokens else ready.agent.generation.maxOutputTokens
        val replyRoom = minOf(reply ?: TextBudget.DEFAULT_REPLY_ROOM, window / 4)
        val overhead = runner.estimatePromptTokens(AgentRunRequest(offered(ready.agent, screens = true, tools, memorySave = true), ready.modelId, history, extraToolIds = if (tools) extraTools else emptySet()))
        return ((window - replyRoom - overhead).toLong() * 4 / 5).coerceIn(TextBudget.MIN_BRIEF_TOKENS.toLong(), TextBudget.MAX_BRIEF_TOKENS.toLong()).toInt()
    }

    /**
     * [agent] with the tools a step offers: none at all, or its own without what the step has no use for: the screen
     * family when the objective allows no screens, `memory_save` unless saving is wanted ([memorySave]), and
     * `permissions_request` unless the agent has a phone tool it could be about (it only checks what stands in the way of
     * one; agents have every permission their tools need).
     */
    private fun offered(agent: AgentProfile, screens: Boolean, tools: Boolean, memorySave: Boolean): AgentProfile {
        if (!tools) return agent.copy(toolIds = emptySet())
        val kept = agent.toolIds.filterTo(LinkedHashSet()) { id ->
            when {
                !screens && id.value.startsWith(SCREEN_FAMILY) -> false
                !memorySave && id == MemoryTools.SAVE_ID -> false
                id == PermissionRequestTool.ID -> agent.toolIds.any { it in PHONE_TOOLS }
                else -> true
            }
        }
        return if (kept.size == agent.toolIds.size) agent else agent.copy(toolIds = kept)
    }

    companion object {
        /**
         * The tool families [task]'s own words (title, instructions, completion criteria) clearly need
         * ([com.aicontrolcenter.framework.agents.ToolMenu.familiesNeededBy]): offered from a work run's first call.
         */
        fun neededFamilies(task: TaskRecord): List<String> =
            com.aicontrolcenter.framework.agents.ToolMenu.familiesNeededBy(
                listOf(task.title, task.instructions).plus(task.completionCriteria).joinToString("\n"),
            )

        const val TRUNCATED_NOTE = "The answer was cut off at the model's output limit."

        /** Marks a result handed in after the run was stopped early; the reason follows. */
        const val HANDED_IN_NOTE = "Partial result, handed in early because the work was stopped:"

        /** Said to the owner of a run stopped early that handed in what it had. */
        const val USED_WHAT_IT_HAD = "It handed in what it had, and that is used."

        /** The phone tools a permission check can be about: every operator tool but the check itself and the web tools. */
        private val PHONE_TOOLS: Set<com.aicontrolcenter.core.ToolId> =
            com.aicontrolcenter.core.operator.OperatorTools.all.map { it.id }.filterTo(HashSet()) { it != PermissionRequestTool.ID && !it.value.startsWith("web.") }

        /** The tool ids of the screen family ("screen.read", "screen.operate", …). */
        const val SCREEN_FAMILY = "screen."

        /**
         * Whether a step that only answers from its brief (a plan, a review, the Director's decision, the final document)
         * is offered [ready]'s tools: never. Measured with the two default on-phone models: with tools on these calls one
         * called a tool instead of planning, one asked for a permission instead of deciding, and their definitions were
         * close to half of the request. Since the token saver (5 December 2026) the same holds for models off this phone:
         * the tools were rarely used there and their definitions were sent on every such call. A reviewer's facts are
         * looked up by the framework's look-up step before the review instead.
         */
        @Suppress("UNUSED_PARAMETER")
        fun offersTools(ready: Readiness.Ready): Boolean = false
    }
}
