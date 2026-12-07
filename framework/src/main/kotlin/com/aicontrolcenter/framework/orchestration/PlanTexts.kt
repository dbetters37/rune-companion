package com.aicontrolcenter.framework.orchestration

/**
 * The fixed words that "objectives that finish honestly" adds to the planning, recovery and work briefs. Each is short
 * on purpose: every word here is sent on every plan or work call.
 */
internal object PlanTexts {
    /** Bench run 6: the plan turned the owner's "4 friends" into "4 people", and the work followed the plan. */
    const val OWNER_FACTS_RULE = "Keep the owner's numbers and facts exactly as written (\"4 friends\" stays \"4 friends\")."

    /** Heads the app-written list of files in a work brief. */
    const val H_FILES = "## Files"

    /** Opens that list. */
    const val FILES_INTRO = "Written by the app from the workspace and this objective's records:"

    /** The most lines the list has (review of 7 December 2026: 20 long lines were up to about 700 tokens on every work call). */
    const val MAX_FILE_LINES = 8

    /** Opens the recovery brief. */
    const val RECOVER_INTRO = "A task of the plan failed for good. Plan at most 2 new tasks that get its work done another way, " +
        "or none when it cannot be done."

    /** The recovery brief's rule. */
    const val RECOVER_RULE = "Do not repeat what failed: use another agent, tool or way. The new tasks see only their own instructions and " +
        "the results the failed task was given."

    /** Heads the failed task in the recovery brief. */
    const val H_FAILED = "## The task that failed"

    /** Heads what is done in the recovery brief. */
    const val H_DONE = "## Done so far"

    /** Labels why the task failed. */
    const val FAILED_LABEL = "Why it failed"

    /** The most tasks a recovery may plan. */
    const val MAX_REPLACEMENTS = 2

    /**
     * The one line of the planning brief on which code can run here, from the team's tools and whether Termux is set up
     * (read from the tool, never assumed); says so when nobody on the team can run code.
     */
    fun codeLine(js: Boolean, termux: Boolean, jsName: String = "scripts_run_js", termuxName: String = "termux_run"): String {
        val where = when {
            js && termux -> "Code runs as JavaScript ($jsName) or as Python, Node or shell in Termux ($termuxName)."
            js -> "Code runs only as JavaScript ($jsName), not Python, Node or shell."
            termux -> "Code runs only in Termux ($termuxName): Python, Node or shell."
            else -> return "Nobody on the team can run code."
        }
        return "$where A program is ONE task for an agent that runs code: write, run, fix, save."
    }
}
