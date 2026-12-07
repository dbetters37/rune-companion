package com.aicontrolcenter.framework.tools

/**
 * A tool that works only once something outside this app is set up (Termux): it says whether it can run here now. Read by
 * the planning brief, which tells the Director which code can run on this phone; a tool that does not implement it is
 * taken as ready when registered.
 */
interface ToolReadiness {
    /** Whether a call could run here now; no side effects. */
    suspend fun readyHere(): Boolean
}
