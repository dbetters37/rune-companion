package com.aicontrolcenter.device.brain

import com.aicontrolcenter.core.localbrain.InstalledLocalModel
import com.aicontrolcenter.core.localbrain.LocalModelCatalogEntry
import com.aicontrolcenter.core.localbrain.LocalModelFile
import com.aicontrolcenter.core.localbrain.LocalModelId
import com.aicontrolcenter.core.localbrain.LocalModelOrigin
import com.aicontrolcenter.core.localbrain.LocalModelSettings
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

/**
 * The two small files the model store keeps beside the model files: the list of installed files ([readInstalled],
 * [writeInstalled]) and, for each transfer that has not finished, what it was ([PartRecord]). Both are written to a
 * new file and renamed over the old one, so a process that dies while writing leaves the old one whole.
 */
internal object ModelIndex {
    const val INDEX_FILE: String = "models.json"
    const val PART_SUFFIX: String = ".part"
    const val RECORD_SUFFIX: String = ".json"

    /**
     * The installed files as listed in [index], each with its path in [folder]. A catalogue file takes its title,
     * settings and licence from the current [catalogue], so an update of the app that changes them takes effect.
     * Unreadable entries are skipped; a missing or unreadable index is an empty list.
     */
    fun readInstalled(index: File, folder: File, catalogue: List<LocalModelCatalogEntry>): List<InstalledLocalModel> {
        if (!index.isFile) return emptyList()
        val array = try {
            JSONObject(index.readText()).optJSONArray("installed") ?: return emptyList()
        } catch (e: Exception) {
            return emptyList()
        }
        val byId = catalogue.associateBy { it.id }
        return (0 until array.length()).mapNotNull { at ->
            try {
                val o = array.getJSONObject(at)
                val id = LocalModelId(o.getString("id"))
                if (!id.isWellFormed) return@mapNotNull null
                val fileName = o.getString("fileName")
                if (fileName.contains('/') || fileName.startsWith(".")) return@mapNotNull null
                val origin = LocalModelOrigin.valueOf(o.getString("origin"))
                val entry = byId[id]?.takeIf { origin == LocalModelOrigin.CATALOGUE }
                InstalledLocalModel(
                    id = id,
                    title = entry?.title ?: o.getString("title"),
                    fileName = fileName,
                    path = File(folder, fileName).absolutePath,
                    sizeBytes = o.getLong("sizeBytes"),
                    sha256 = o.optString("sha256").takeIf { it.length == 64 },
                    origin = origin,
                    settings = entry?.settings ?: settingsOf(o.optJSONObject("settings")),
                    scoredByUs = entry?.scoredByUs ?: o.optBoolean("scoredByUs", false),
                    licenceName = entry?.licenceName ?: o.optString("licenceName").takeIf { it.isNotEmpty() },
                    installedAt = o.optLong("installedAt", 0),
                    moreFiles = moreFilesOf(o.optJSONArray("moreFiles")) ?: return@mapNotNull null,
                )
            } catch (e: Exception) {
                null
            }
        }
    }

    fun writeInstalled(index: File, installed: List<InstalledLocalModel>) {
        val array = JSONArray()
        installed.forEach { model ->
            array.put(
                JSONObject()
                    .put("id", model.id.value)
                    .put("title", model.title)
                    .put("fileName", model.fileName)
                    .put("sizeBytes", model.sizeBytes)
                    .put("sha256", model.sha256 ?: "")
                    .put("origin", model.origin.name)
                    .put("settings", settingsJson(model.settings))
                    .put("scoredByUs", model.scoredByUs)
                    .put("licenceName", model.licenceName ?: "")
                    .put("installedAt", model.installedAt)
                    .put(
                        "moreFiles",
                        JSONArray().apply {
                            model.moreFiles.forEach { put(JSONObject().put("fileName", it.fileName).put("sizeBytes", it.sizeBytes).put("sha256", it.sha256 ?: "")) }
                        },
                    ),
            )
        }
        writeAtomically(index, JSONObject().put("version", 1).put("installed", array).toString())
    }

    /** The other files of a model made of several; null when one of them is unreadable (the entry is then skipped). */
    private fun moreFilesOf(array: JSONArray?): List<LocalModelFile>? {
        if (array == null) return emptyList()
        return (0 until array.length()).map { at ->
            val o = array.getJSONObject(at)
            val fileName = o.getString("fileName")
            if (fileName.contains('/') || fileName.startsWith(".")) return null
            LocalModelFile(fileName, o.getLong("sizeBytes"), o.optString("sha256").takeIf { it.length == 64 })
        }
    }

    private fun settingsJson(settings: LocalModelSettings): JSONObject = JSONObject()
        .put("contextWindow", settings.contextWindow)
        .put("answerCap", settings.answerCap)
        .put("windowMarginPercent", settings.windowMarginPercent)
        .put("thinkingBudget", settings.thinkingBudget ?: -1)
        .put("toolCalling", settings.toolCalling)
        .put("residentBytes", settings.residentBytes ?: -1)

    private fun settingsOf(o: JSONObject?): LocalModelSettings {
        if (o == null) return LocalModelSettings()
        return try {
            LocalModelSettings(
                contextWindow = o.optInt("contextWindow", LocalModelSettings.DEFAULT_CONTEXT_WINDOW),
                answerCap = o.optInt("answerCap", LocalModelSettings.DEFAULT_ANSWER_CAP),
                windowMarginPercent = o.optInt("windowMarginPercent", LocalModelSettings.DEFAULT_WINDOW_MARGIN_PERCENT),
                thinkingBudget = o.optInt("thinkingBudget", -1).takeIf { it >= 0 },
                toolCalling = o.optBoolean("toolCalling", true),
                residentBytes = o.optLong("residentBytes", -1).takeIf { it > 0 },
            )
        } catch (e: IllegalArgumentException) {
            LocalModelSettings()
        }
    }

    /**
     * What a transfer that has not finished was: kept beside its `.part` file, so a new start of the app (after the
     * phone ended its process) knows whether the owner had it running and may go on with it by itself.
     */
    data class PartRecord(
        val id: LocalModelId,
        val bytesTotal: Long,
        /** True while the owner wants it to go on; false once paused or stopped by a failure. */
        val running: Boolean,
        val allowMobileData: Boolean,
    ) {
        fun write(file: File) = writeAtomically(
            file,
            JSONObject().put("id", id.value).put("bytesTotal", bytesTotal).put("running", running).put("allowMobileData", allowMobileData).toString(),
        )

        companion object {
            fun read(file: File): PartRecord? = try {
                val o = JSONObject(file.readText())
                PartRecord(LocalModelId(o.getString("id")), o.getLong("bytesTotal"), o.getBoolean("running"), o.optBoolean("allowMobileData", false))
                    .takeIf { it.id.isWellFormed }
            } catch (e: Exception) {
                null
            }
        }
    }

    fun writeAtomically(target: File, text: String) {
        val temp = File(target.parentFile, target.name + ".new")
        temp.writeText(text)
        if (!temp.renameTo(target)) {
            target.delete()
            if (!temp.renameTo(target)) throw IOException("Could not replace ${target.name}")
        }
    }
}
