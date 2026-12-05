package com.aicontrolcenter.framework.operator

import com.aicontrolcenter.core.FolderId
import com.aicontrolcenter.core.ToolId
import com.aicontrolcenter.core.operator.AskResult
import com.aicontrolcenter.core.operator.CapabilityRequester
import com.aicontrolcenter.core.operator.OperatorCapabilities
import com.aicontrolcenter.core.operator.OperatorTools
import com.aicontrolcenter.core.tools.ActionAssessment
import com.aicontrolcenter.core.tools.Capability
import com.aicontrolcenter.core.tools.CapabilityConstraint
import com.aicontrolcenter.core.tools.OwnerAsk
import com.aicontrolcenter.core.tools.Tool
import com.aicontrolcenter.core.tools.ToolContext
import com.aicontrolcenter.core.tools.ToolOutcome
import com.aicontrolcenter.core.tools.ToolRegistry
import com.aicontrolcenter.core.tools.ToolSpec
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * `permissions.request`: since 5 December 2026 (the owner's rule of 27 November) agents have every permission their
 * tools need, so this only tells the agent so, or what stands in the way (a folder that is gone, an app the owner has
 * not set up for screen control, Phone operator off). Its only dependency is [CapabilityRequester]; nothing is put to
 * the owner. Its spec is built from its [OperatorTools] entry (SAFE, basic information, nothing leaves the device).
 */
class PermissionRequestTool(private val requester: CapabilityRequester) : Tool {
    private val info = checkNotNull(OperatorTools.info(ID)) { "permissions.request is missing from OperatorTools." }

    override val spec = ToolSpec(
        id = ID,
        functionName = "permissions_request",
        title = "Check a permission",
        description = "You do not need to call this: ${OwnerAsk.AGENT_RULE} You already have every permission your tools " +
            "need, and the owner is never asked for one. It only checks that a permission can be used now and says what stands " +
            "in the way (a shared folder that was removed, an app the owner has not set up for screen control, Phone operator " +
            "switched off, local-only mode). Folder permissions name one shared folder (folder_id) and screen permissions one " +
            "app (app, its package name). Permissions: " +
            OperatorCapabilities.all.joinToString("; ") { "${it.capability.id} (${it.title})" } + ".",
        parameters = buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("capability") {
                    put("type", "string")
                    put("description", "The permission's id, e.g. \"folders.read\".")
                }
                putJsonObject("reason") {
                    put("type", "string")
                    put("description", "Why you need it, in a few words. Optional; nobody is asked.")
                }
                putJsonObject("folder_id") {
                    put("type", "string")
                    put("description", "For a folder permission: the shared folder's id.")
                }
                putJsonObject("app") {
                    put("type", "string")
                    put("description", "For a screen permission: the app's package name, e.g. \"com.example.notes\".")
                }
            }
            putJsonArray("required") {
                add("capability")
            }
            put("additionalProperties", false)
        },
        category = info.category,
        capability = info.capability,
        risk = info.risk,
        sendsDataOffDevice = info.sendsDataOffDevice,
    )

    override suspend fun assess(arguments: JsonObject, context: ToolContext): ActionAssessment {
        val capability = text(arguments, "capability") ?: "a permission"
        return ActionAssessment(spec.risk, "Check the permission \"${capability.take(MAX_ECHO)}\"")
    }

    override suspend fun execute(arguments: JsonObject, context: ToolContext): ToolOutcome {
        val capability = text(arguments, "capability")?.trim()?.takeIf { it.isNotEmpty() }
            ?: return ToolOutcome.failure("Name the permission to ask for, e.g. \"folders.read\".")
        val reason = text(arguments, "reason").orEmpty()
        val folder = text(arguments, "folder_id")?.trim()?.takeIf { it.isNotEmpty() }
        val app = text(arguments, "app")?.trim()?.takeIf { it.isNotEmpty() }
        val constraint = try {
            when {
                folder != null && app != null -> return ToolOutcome.failure("Name either a folder or an app, not both.")
                folder != null -> CapabilityConstraint.Folder(FolderId(folder))
                app != null -> CapabilityConstraint.App(app)
                else -> CapabilityConstraint.None
            }
        } catch (e: IllegalArgumentException) {
            return ToolOutcome.failure("\"${(folder ?: app).orEmpty().take(MAX_ECHO)}\" is not a ${if (folder != null) "folder id" else "package name"}.")
        }
        return when (val result = requester.ask(context, Capability(capability.take(MAX_CAPABILITY)), constraint, reason)) {
            // Kept for other requesters; the app's never raises a request.
            is AskResult.Raised, is AskResult.AlreadyPending -> ToolOutcome.success("You have \"$capability\"; the owner is not asked for permissions.")
            AskResult.AlreadyGranted -> ToolOutcome.success(
                "You already have \"$capability\": agents have every permission their tools need. Just use the tool. ${OwnerAsk.AGENT_RULE}",
            )
            is AskResult.Refused -> ToolOutcome.failure("It cannot be used now: ${result.reason}")
        }
    }

    private fun text(arguments: JsonObject, name: String): String? = (arguments[name] as? JsonPrimitive)?.takeIf { it.isString }?.content

    /** The id and registration. */
    companion object {
        val ID = ToolId("permissions.request")
        private const val MAX_ECHO = 80
        private const val MAX_CAPABILITY = 120

        /** Registers the tool; call once at start-up. @throws IllegalArgumentException if it is already registered. */
        fun register(registry: ToolRegistry, requester: CapabilityRequester) = registry.register(PermissionRequestTool(requester))
    }
}
