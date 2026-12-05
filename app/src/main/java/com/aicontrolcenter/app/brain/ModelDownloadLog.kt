package com.aicontrolcenter.app.brain

import com.aicontrolcenter.app.ui.brain.sizeText
import com.aicontrolcenter.core.activity.ActivityRecorder
import com.aicontrolcenter.core.activity.ActivityType
import com.aicontrolcenter.core.activity.Severity
import com.aicontrolcenter.core.localbrain.LocalModelDownload
import com.aicontrolcenter.core.localbrain.LocalModelId
import com.aicontrolcenter.core.localbrain.LocalModelStore

/**
 * Writes the model downloads into the activity log as the owner's own actions: when one starts, finishes, fails or is
 * given up. Fed every value of [LocalModelStore.downloads] ([onChange]); it remembers what it saw, so a progress
 * update writes nothing.
 */
class ModelDownloadLog(private val store: LocalModelStore, private val activity: ActivityRecorder) {
    private enum class Seen { ACTIVE, PAUSED, DONE, FAILED, CANCELLED }

    private val seen = HashMap<LocalModelId, Seen>()

    suspend fun onChange(downloads: Map<LocalModelId, LocalModelDownload>) {
        for ((id, download) in downloads) {
            val now = when (download) {
                is LocalModelDownload.Waiting, is LocalModelDownload.Running, is LocalModelDownload.Verifying -> Seen.ACTIVE
                is LocalModelDownload.Paused -> Seen.PAUSED
                is LocalModelDownload.Done -> Seen.DONE
                is LocalModelDownload.Failed -> Seen.FAILED
                is LocalModelDownload.Cancelled -> Seen.CANCELLED
            }
            val before = seen.put(id, now)
            if (before == now) continue
            val name = title(id)
            val what = if (download.fromThisPhone) "Adding the model file" else "Downloading the model file"
            when (download) {
                is LocalModelDownload.Done -> record(
                    if (download.fromThisPhone) "Model file added: $name" else "Model file downloaded: $name",
                    gb(download.model.totalBytes) + when {
                        download.fromThisPhone -> ", copied whole."
                        download.model.moreFiles.isNotEmpty() -> " in ${download.model.moreFiles.size + 1} files, checked: each is the expected file."
                        else -> ", checked: it is the expected file."
                    },
                )
                is LocalModelDownload.Failed -> record("$what stopped: $name", download.why.sentence, Severity.WARNING)
                is LocalModelDownload.Cancelled -> record("$what given up: $name", "What had arrived was deleted.")
                is LocalModelDownload.Paused -> if (before == Seen.ACTIVE) record("$what paused: $name", "${gb(download.bytesDone)} of ${gb(download.bytesTotal)} kept.")
                else -> if (before == null || before == Seen.FAILED || before == Seen.CANCELLED || before == Seen.DONE) {
                    record("$what: $name", if (download.fromThisPhone) "From a file on this phone." else "From the internet; it goes on in the background.")
                } else if (before == Seen.PAUSED) {
                    record("$what again: $name", "It goes on from where it stopped.")
                }
            }
        }
        seen.keys.retainAll(downloads.keys)
    }

    private fun title(id: LocalModelId): String = store.catalogue.firstOrNull { it.id == id }?.title ?: id.value

    private suspend fun record(title: String, detail: String, severity: Severity = Severity.INFO) {
        activity.record(type = ActivityType.USER_ACTION, title = title, detail = detail, severity = severity)
    }

    private fun gb(bytes: Long): String = sizeText(bytes)
}
