package com.aicontrolcenter.core.operator

import com.aicontrolcenter.core.tools.Capability
import com.aicontrolcenter.core.tools.CapabilityInfo
import com.aicontrolcenter.core.tools.ConstraintKind
import com.aicontrolcenter.core.tools.ToolCategory

/**
 * The phone operator's capabilities, with what the owner is told about each. Since 5 December 2026 (the owner's rule
 * of 27 November, [OwnerAskRules]) every one is allowed for every agent that has a tool needing it: nothing is granted
 * or asked per agent, per task or per call. Folder capabilities still name one shared folder and screen capabilities
 * one app the owner authorised ([CapabilityInfo.constrainedBy]). Register [all] in the capability registry at start-up.
 */
object OperatorCapabilities {
    val WORKSPACE_READ = Capability("workspace.read")
    val WORKSPACE_WRITE = Capability("workspace.write")
    val FOLDERS_READ = Capability("folders.read")
    val FOLDERS_WRITE = Capability("folders.write")
    val MEDIA_READ = Capability("media.read")
    val APPS_OPEN = Capability("apps.open")
    val APPS_COMPOSE = Capability("apps.compose")
    val APPS_MANAGE = Capability("apps.manage")
    val WEB_READ = Capability("web.read")
    val WEB_SEARCH = Capability("web.search")
    val SCREEN_READ = Capability("screen.read")
    val SCREEN_OPERATE = Capability("screen.operate")
    val SCRIPTS_JS = Capability("scripts.js")
    val SCRIPTS_SHELL = Capability("scripts.shell")
    val SCRIPTS_TERMUX = Capability("scripts.termux")

    /**
     * The capabilities an agent needed the owner's grant for before 5 December 2026. Their first use by an agent is
     * logged as "Done without asking", so the owner sees what used to be asked.
     */
    val ASKED_BEFORE: Set<Capability> by lazy { all.map { it.capability }.toSet() - WORKSPACE_READ }

    val all: List<CapabilityInfo> = listOf(
        CapabilityInfo(
            WORKSPACE_READ, "Read the workspace",
            "List, read and search files in the agents' workspace, a folder inside this app.",
            ToolCategory.WORKSPACE, grantedByDefault = true,
        ),
        CapabilityInfo(
            WORKSPACE_WRITE, "Change the workspace",
            "Create, edit, move and trash files in the agents' workspace. A file that is replaced is kept in the workspace trash. " +
                "Runs without asking you.",
            ToolCategory.WORKSPACE, grantedByDefault = true,
        ),
        CapabilityInfo(
            FOLDERS_READ, "Read a shared folder",
            "List and read files in one folder you picked, and copy them into the workspace. Given per folder.",
            ToolCategory.FILES, grantedByDefault = true, constrainedBy = ConstraintKind.FOLDER,
        ),
        CapabilityInfo(
            FOLDERS_WRITE, "Change a shared folder",
            "Create, rename, replace, copy and delete files in one folder you picked. Runs without asking you; shared folders " +
                "have no trash, so every change is in the activity log. Folders you shared as read-only stay read-only.",
            ToolCategory.FILES, grantedByDefault = true, constrainedBy = ConstraintKind.FOLDER,
        ),
        CapabilityInfo(
            MEDIA_READ, "See photos and videos",
            "List photos and videos (names, dates, sizes) and copy chosen ones into the workspace. Needs Android's photo and video access.",
            ToolCategory.MEDIA, grantedByDefault = true,
        ),
        CapabilityInfo(
            APPS_OPEN, "Open apps and links",
            "Open installed apps, web pages and app links. Links that start a call, a message or a payment ask you first. " +
                "Blocked in local-only mode for links.",
            ToolCategory.APPS, grantedByDefault = true,
        ),
        CapabilityInfo(
            APPS_COMPOSE, "Prepare messages",
            "Open a prefilled email, text message, dialer or share screen. Nothing is sent: you send it in that app. " +
                "Blocked in local-only mode, because that app receives the text or file and may send it on.",
            ToolCategory.APPS, grantedByDefault = true,
        ),
        CapabilityInfo(
            APPS_MANAGE, "Install and remove apps",
            "Ask Android to install an app from the workspace or to remove an app. Android's own confirmation still shows; " +
                "this app does not ask you on top of it.",
            ToolCategory.APPS, grantedByDefault = true,
        ),
        CapabilityInfo(
            WEB_READ, "Read web pages",
            "Download a web page and read its text. The website learns the address asked for. Blocked in local-only mode.",
            ToolCategory.WEB, grantedByDefault = true,
        ),
        CapabilityInfo(
            WEB_SEARCH, "Search the web",
            "Look words up with a search engine: Wikipedia, or Brave Search with your own key from Settings. The search " +
                "engine learns the search words. Blocked in local-only mode.",
            ToolCategory.WEB, grantedByDefault = true,
        ),
        CapabilityInfo(
            SCREEN_READ, "See an app's screen",
            "Read the text and controls on the screen of an app you authorised. Given per app.",
            ToolCategory.ACCESSIBILITY, grantedByDefault = true, constrainedBy = ConstraintKind.APP,
        ),
        CapabilityInfo(
            SCREEN_OPERATE, "Use an app's screen",
            "Tap, type and scroll in an app you authorised, without asking you, except sending a message, calling, buying or " +
                "paying, and the dangerous pages of Android's Settings (reset, screen lock and passwords, accounts, special powers " +
                "for other apps): those ask you first. They are recognised by their words, which can miss some. Password fields, " +
                "the lock screen and this app are never operated. Blocked in local-only mode, because the app may send data off this phone.",
            ToolCategory.ACCESSIBILITY, grantedByDefault = true, constrainedBy = ConstraintKind.APP,
        ),
        CapabilityInfo(
            SCRIPTS_JS, "Run JavaScript",
            "Run small JavaScript programs in a sealed sandbox inside this app, with no access to the phone.",
            ToolCategory.SCRIPTS, grantedByDefault = true,
        ),
        CapabilityInfo(
            SCRIPTS_SHELL, "Run shell commands",
            "Run commands in the workspace with Android's shell, as this app. Commands run without asking you each time, unless " +
                "you turn on \"Ask me before each shell command\" in Settings. Android's system commands (such as am, pm, input " +
                "and settings) are refused, because Android does not let this app use them. A command can use the internet, so this " +
                "is blocked in local-only mode.",
            ToolCategory.SCRIPTS, grantedByDefault = true,
        ),
        CapabilityInfo(
            SCRIPTS_TERMUX, "Run Termux commands",
            "Run commands in the Termux app, with everything Termux can reach, the internet included. Commands run without asking " +
                "you each time, unless you turn on \"Ask me before each shell command\" in Settings. Blocked in local-only mode.",
            ToolCategory.SCRIPTS, grantedByDefault = true,
        ),
    )
}
