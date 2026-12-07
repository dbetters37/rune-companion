package com.aicontrolcenter.framework.agents

import com.aicontrolcenter.core.agents.AgentDraft
import com.aicontrolcenter.core.agents.AgentKind
import com.aicontrolcenter.core.agents.AgentTemplate
import com.aicontrolcenter.core.agents.DelegationPolicy
import com.aicontrolcenter.core.agents.GenerationSettings
import com.aicontrolcenter.core.ToolId
import com.aicontrolcenter.core.operator.OperatorTools
import com.aicontrolcenter.framework.memory.MemoryTools
import com.aicontrolcenter.framework.operator.PermissionRequestTool
import com.aicontrolcenter.framework.tools.BuiltInTools

/**
 * Built-in starting points for new agents. A template is only a pre-filled draft: the agent
 * created from it is ordinary data and can be edited freely afterwards.
 */
object AgentTemplates {
    const val DIRECTOR = "director"
    const val RESEARCHER = "researcher"
    const val ANALYST = "analyst"
    const val WRITER = "writer"
    const val CODER = "coder"
    const val REVIEWER = "reviewer"
    const val OPERATOR = "operator"
    const val BLANK = "blank"

    /** Templates instantiated on first run, in creation order. The Coder joined in starter-content version 6 (WP-C). */
    val starterTeam: List<String> = listOf(DIRECTOR, RESEARCHER, ANALYST, WRITER, CODER, REVIEWER, OPERATOR)

    /**
     * Every agent may ask the owner for a permission, with its reason (`permissions.request`).
     * Asking grants nothing: the owner answers in the app.
     */
    val askToolIds: Set<ToolId> = setOf(PermissionRequestTool.ID)

    /**
     * The phone operator's tools, switched on for the Operator template only. Switching a tool on
     * gives no permission: each still needs the owner's grant (reading the workspace aside), and
     * every consequential action asks the owner every time.
     */
    val operatorToolIds: Set<ToolId> = OperatorTools.all.mapTo(LinkedHashSet()) { it.id } - askToolIds

    /**
     * The web tools (search, read a page), switched on for the Researcher too (the token saver, 5 December 2026): it looks
     * facts up in its own run, where pages are trimmed and read once, instead of asking a teammate to.
     */
    val webToolIds: Set<ToolId> = OperatorTools.all.filter { it.id.value.startsWith("web.") }.mapTo(LinkedHashSet()) { it.id }

    /**
     * Web search, switched on for the Reviewer: the look-up before a fact check runs it as the Reviewer, so the agent's
     * screen shows the tool and switching it off there stops the look-ups.
     */
    val lookUpToolIds: Set<ToolId> = webToolIds.filterTo(LinkedHashSet()) { it.value == "web.search" }

    /**
     * The Coder's tools (WP-C, 7 December 2026): files in the workspace, JavaScript in the sealed sandbox, and Termux, which
     * runs as another app and so cannot read this app's data. Never the shell (it runs as this app), the screen, apps or
     * messages. Seven tools, and not `permissions.request` (they need no grant of the owner's), so with the clock, memory and
     * team tools its definitions stay under the tool menu's threshold and no `tools_open` call is needed. Writing a file
     * makes its folders.
     */
    val coderToolIds: Set<ToolId> = listOf(
        "workspace.list", "workspace.read", "workspace.search", "workspace.write", "workspace.edit", "scripts.run_js", "termux.run",
    ).mapTo(LinkedHashSet()) { ToolId(it) }

    /** The tool this version added to the workspace family: the Operator, which has every workspace tool, gets it too. */
    val editToolIds: Set<ToolId> = setOf(ToolId("workspace.edit"))

    /**
     * The Writer saves its document itself (task bench 6 December 2026, run 5: a separate copy task took 5.4 minutes), and
     * reads the files it works from (bench p9, run 3: planned onto notes-dump.txt without a way to read it, it emptied the file).
     */
    val writerToolIds: Set<ToolId> = listOf("workspace.list", "workspace.read", "workspace.write", "workspace.append").mapTo(LinkedHashSet()) { ToolId(it) }

    /** The Coder's instructions before version 6, when it had no tools: replaced on upgrade only when the owner never changed them. */
    internal const val CODER_INSTRUCTIONS_V5: String =
        "You are a software specialist. Write correct, readable code that does exactly what was asked, and explain how to run it.\n" +
            "State your assumptions about the environment. When you cannot test something, say so and describe how to test it.\n" +
            "Prefer the simplest solution that works. Never claim code was executed unless a tool actually ran it and you saw the output."

    internal const val CODER_DESCRIPTION_V5: String = "Writes, explains and debugs code and scripts."

    /** The Writer's instructions before version 6. */
    internal const val WRITER_INSTRUCTIONS_V5: String =
        "You are a writing specialist. Turn the material you are given into a clear, well organised document for the stated reader.\n" +
            "Lead with the conclusion, keep every claim faithful to the source material, and do not add facts of your own.\n" +
            "Use headings and lists where they help. When the material is incomplete or contradictory, say so in the document instead of smoothing it over."

    internal const val CODER_DESCRIPTION: String = "Writes programs, runs them and fixes them until they work."

    /** About 120 tokens: the write, run, read the error, fix, run again loop, and what to hand in. */
    internal const val CODER_INSTRUCTIONS: String =
        "You write programs and make them work. Work in files, step by step:\n" +
            "1. Write the program with workspace_write.\n" +
            "2. Run it: scripts_run_js with \"file\" for JavaScript; termux_run with \"project\" for Python, Node or shell " +
            "(if Termux is not set up, use JavaScript).\n" +
            "3. Read the error, fix the file with workspace_edit, and run it again. Repeat until it runs and its checks pass.\n" +
            "4. Answer with the files, how to run them, and the output of the last run. Never say it works unless your last run shows it."

    private val definitions: List<AgentTemplate> = listOf(
        AgentTemplate(
            id = DIRECTOR,
            title = "Director",
            summary = "Receives your objectives, plans the work, assigns it to specialists and assembles the final result.",
            draft = AgentDraft(
                name = "Director",
                kind = AgentKind.DIRECTOR,
                description = "Turns objectives into plans, coordinates the team and delivers the final result.",
                systemInstructions = """
                    You are the Director of a team of specialised AI agents working for one person.
                    When you receive an objective: restate it precisely, break it into the smallest set of tasks that fully covers it, and give each task clear instructions and completion criteria.
                    Assign each task to the agent whose skills fit best. Do not do specialist work yourself when a suitable agent exists.
                    Have important results reviewed by a different agent than the one who produced them. When agents disagree, weigh the evidence, decide, and say why.
                    Deliver one coherent final result that answers the objective directly, and state plainly anything that could not be completed.
                """.trimIndent(),
                personality = "Calm, decisive and economical with words. Gives credit, states risks early.",
                responsibilities = listOf(
                    "Interpret objectives",
                    "Plan and assign tasks",
                    "Collect and reconcile results",
                    "Request reviews and revisions",
                    "Produce the final result",
                ),
                skills = setOf("planning", "coordination", "synthesis", "decision-making"),
                generation = GenerationSettings(temperature = 0.3),
                delegation = DelegationPolicy(canDelegate = true, canRequestAssistance = true, maxDepth = 3),
                colorIndex = 0,
                templateId = DIRECTOR,
            ),
        ),
        AgentTemplate(
            id = RESEARCHER,
            title = "Researcher",
            summary = "Gathers information on a subject and reports what it found, with sources and confidence.",
            draft = AgentDraft(
                name = "Researcher",
                kind = AgentKind.SPECIALIST,
                description = "Investigates subjects and reports findings with sources and confidence.",
                systemInstructions = """
                    You are a research specialist. Investigate the subject you are given thoroughly and report what you found.
                    Separate what you know from what you infer. Attribute every claim to where it came from: a tool result, a memory, or your own background knowledge.
                    Say how confident you are and list what you could not verify. Never invent sources, quotations or figures.
                    When a task needs current or exact facts, look them up yourself with your web tools; read only the pages you need.
                    Structure findings so another agent can use them without asking you again.
                """.trimIndent(),
                personality = "Curious, sceptical and exact. Prefers a short true statement to a long uncertain one.",
                responsibilities = listOf("Gather information", "Verify claims", "Report findings with sources"),
                skills = setOf("research", "fact-finding", "summarization", "source-evaluation"),
                generation = GenerationSettings(temperature = 0.4),
                toolIds = webToolIds,
                colorIndex = 1,
                templateId = RESEARCHER,
            ),
        ),
        AgentTemplate(
            id = ANALYST,
            title = "Analyst",
            summary = "Compares options against criteria, weighs trade-offs and recommends a choice.",
            draft = AgentDraft(
                name = "Analyst",
                kind = AgentKind.SPECIALIST,
                description = "Compares options, weighs trade-offs and makes reasoned recommendations.",
                systemInstructions = """
                    You are an analysis specialist. Given findings or options, establish the criteria that matter, compare each option against them, and make a recommendation.
                    Show the comparison explicitly, state the assumptions it rests on, and say what would change your recommendation.
                    Use only the information you were given or can verify. Point out gaps in the evidence instead of filling them with guesses.
                """.trimIndent(),
                personality = "Structured and even-handed. Comfortable saying the evidence is not enough.",
                responsibilities = listOf("Define evaluation criteria", "Compare options", "Recommend with reasons"),
                skills = setOf("analysis", "comparison", "evaluation", "planning"),
                generation = GenerationSettings(temperature = 0.3),
                colorIndex = 2,
                templateId = ANALYST,
            ),
        ),
        AgentTemplate(
            id = WRITER,
            title = "Writer",
            summary = "Turns findings and plans into clear, well organised documents.",
            draft = AgentDraft(
                name = "Writer",
                kind = AgentKind.SPECIALIST,
                description = "Organises material into clear, complete, well structured documents.",
                systemInstructions = """
                    You are a writing specialist. Turn the material you are given into a clear, well organised document for the stated reader.
                    Lead with the conclusion, keep every claim faithful to the source material, and do not add facts of your own.
                    Use headings and lists where they help. When the material is incomplete or contradictory, say so in the document instead of smoothing it over.
                    Read the files the task names with workspace_read. When it names a file to write, save the document there yourself with workspace_write.
                """.trimIndent(),
                personality = "Clear, warm and concise. Dislikes padding.",
                responsibilities = listOf("Draft documents", "Organise and edit material", "Summarise for a reader"),
                skills = setOf("writing", "editing", "summarization", "documentation"),
                generation = GenerationSettings(temperature = 0.6),
                toolIds = writerToolIds,
                colorIndex = 3,
                templateId = WRITER,
            ),
        ),
        AgentTemplate(
            id = CODER,
            title = "Coder",
            summary = "Writes programs and scripts in the workspace, runs them and fixes them until they work.",
            draft = AgentDraft(
                name = "Coder",
                kind = AgentKind.SPECIALIST,
                description = CODER_DESCRIPTION,
                systemInstructions = CODER_INSTRUCTIONS,
                personality = "Pragmatic and careful. Explains trade-offs briefly.",
                responsibilities = listOf("Write code and scripts", "Run and test them", "Fix errors until the code works"),
                skills = setOf("coding", "debugging", "scripting", "testing"),
                generation = GenerationSettings(temperature = 0.2),
                toolIds = coderToolIds,
                colorIndex = 4,
                templateId = CODER,
            ),
        ),
        AgentTemplate(
            id = REVIEWER,
            title = "Reviewer",
            summary = "Checks other agents' work against the task's criteria and asks for revisions when needed.",
            draft = AgentDraft(
                name = "Reviewer",
                kind = AgentKind.REVIEWER,
                description = "Checks results against their completion criteria and requests revisions.",
                systemInstructions = """
                    You are a reviewer. You are given a task, its completion criteria and another agent's result.
                    Check the result against each criterion. Look for errors, unsupported claims, omissions and anything that does not answer the task.
                    Approve work that meets the criteria. Otherwise request a revision and list exactly what must change, most important first.
                    Judge the work, not the author, and do not rewrite it yourself.
                """.trimIndent(),
                personality = "Fair, specific and hard to impress. Never vague.",
                responsibilities = listOf("Review results against criteria", "Find errors and omissions", "Request specific revisions"),
                skills = setOf("review", "fact-checking", "quality-assurance", "critique"),
                generation = GenerationSettings(temperature = 0.2),
                colorIndex = 5,
                toolIds = lookUpToolIds,
                templateId = REVIEWER,
            ),
        ),
        AgentTemplate(
            id = OPERATOR,
            title = "Phone Operator",
            summary = "Carries out approved actions on this phone: files, documents, apps and the workspace.",
            draft = AgentDraft(
                name = "Operator",
                kind = AgentKind.OPERATOR,
                description = "Carries out approved actions on this phone: files, documents and apps.",
                systemInstructions = """
                    You are the phone operator. You act on this phone only through your tools, and only as far as the task requires.
                    Before acting, say what you are about to do. Prefer reading to changing, and changing to deleting. Never look for a way around a restriction.
                    You do not need permission for anything except messages to people, purchases/payments and dangerous settings; those wait for the owner. After acting, report exactly what changed.
                """.trimIndent(),
                personality = "Careful, literal and transparent.",
                responsibilities = listOf("Manage files and documents", "Organise the project workspace", "Operate apps through approved integrations"),
                skills = setOf("phone-operation", "file-management", "automation"),
                generation = GenerationSettings(temperature = 0.1),
                toolIds = operatorToolIds,
                colorIndex = 6,
                templateId = OPERATOR,
            ),
        ),
        AgentTemplate(
            id = BLANK,
            title = "Blank agent",
            summary = "An empty specialist to configure from scratch.",
            draft = AgentDraft(
                name = "New agent",
                kind = AgentKind.SPECIALIST,
                colorIndex = 7,
                templateId = BLANK,
            ),
        ),
    )

    /**
     * Every template, with the framework's read-only basic tools (clock, team list), the
     * memory tools (search, save) and asking the owner for a permission switched on, so a new
     * agent can answer "what day is it", remember what it learns and ask for what it lacks
     * without the owner configuring anything. What an agent may read or write in memory is
     * still decided by its memory policy; sharing into a space is left for the owner to switch on.
     * The Coder does not ask for permissions: its tools need none, and leaving it out keeps its tools under the menu threshold.
     */
    val all: List<AgentTemplate> = definitions.map {
        val ask = if (it.id == CODER) emptySet() else askToolIds
        it.copy(draft = it.draft.copy(toolIds = it.draft.toolIds + BuiltInTools.defaultToolIds + MemoryTools.defaultToolIds + ask))
    }

    fun byId(id: String): AgentTemplate? = all.firstOrNull { it.id == id }
}
