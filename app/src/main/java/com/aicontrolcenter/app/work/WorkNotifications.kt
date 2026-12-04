package com.aicontrolcenter.app.work

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.aicontrolcenter.app.MainActivity
import com.aicontrolcenter.app.R
import com.aicontrolcenter.app.ui.approvals.visible

/**
 * The ongoing "objectives at work" notification: its channel, how a [WorkNotice] looks, and
 * posting it only when the owner allows notifications. While only chat answers are being written it
 * says so instead, with Stop ([buildChat]). Its only actions are Pause and Stop (rule 4).
 */
internal object WorkNotifications {
    const val CHANNEL_ID = "objectives"
    const val NOTIFICATION_ID = 4_001

    /** Low importance: it updates as tasks finish and must never make a sound. */
    fun ensureChannel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(CHANNEL_ID, "Objectives at work", NotificationManager.IMPORTANCE_LOW).apply {
            description = "Shown while the Director and its team work on an objective, with a button to pause."
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    /** Shown under the title while the phone is kept awake (rule 5). */
    const val AWAKE_LINE: String = "Keeping the phone awake while agents work"

    /** The title while only a model file is being downloaded, and the line under the title while other work shows. */
    const val DOWNLOAD_LINE: String = "Downloading a model for On this phone"

    /** The title while only "Test this model" runs, and the line under the title while other work shows. */
    const val TEST_LINE: String = "Testing a model for On this phone"

    /** The line under the title: the phone kept awake, a download and a model test, any of them. */
    private fun subText(awake: Boolean, downloading: Boolean, testing: Boolean = false): String? =
        listOfNotNull(AWAKE_LINE.takeIf { awake }, DOWNLOAD_LINE.takeIf { downloading }, TEST_LINE.takeIf { testing }).joinToString(" · ").ifEmpty { null }

    /**
     * The notification while a model file for On this phone is being downloaded, or a model is being tested ([testing]),
     * and nothing else runs. It has no button: the download or the test is stopped on the On this phone screen; a tap
     * opens the app.
     */
    fun buildDownload(context: Context, downloading: Boolean = true, testing: Boolean = false): Notification =
        NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_director)
            .setContentTitle(if (downloading) DOWNLOAD_LINE else TEST_LINE)
            .setContentText(
                if (downloading) "It goes on when you leave the app. Pause or cancel it on the On this phone screen."
                else "It goes on when you leave the app. Cancel it on the On this phone screen.",
            )
            .apply { if (downloading && testing) setSubText(TEST_LINE) }
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setAllowSystemGeneratedContextualActions(false)
            .setContentIntent(openApp(context, null))
            .setProgress(0, 0, true)
            .build()

    /**
     * The notification while chat answers are being written and no objective runs (Phase 6, A2): "Researcher is
     * answering", or "2 agents are answering", with Stop (which stops every answer being written; what was written so
     * far is kept). Agent names are the owner's; nothing an agent wrote is in it (rule 4).
     */
    fun buildChat(context: Context, chat: ChatNotice, awake: Boolean, downloading: Boolean = false, testing: Boolean = false): Notification {
        val title = if (chat.agentNames.size == 1) "${visible(chat.agentNames.single())} is answering" else "${chat.agentNames.size} agents are answering"
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_director)
            .setContentTitle(title)
            .setContentText("Stop ends the answer. What was written so far is kept.")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setAllowSystemGeneratedContextualActions(false)
            .setContentIntent(openApp(context, null))
            .addAction(R.drawable.ic_stat_stop, "Stop", stopChats(context))
            .setProgress(0, 0, true)
        subText(awake, downloading, testing)?.let(builder::setSubText)
        return builder.build()
    }

    /** The notification for [notice]; null shows the moment before anything is known. [awake]: the phone is kept awake. */
    fun build(context: Context, notice: WorkNotice?, awake: Boolean = false, downloading: Boolean = false, testing: Boolean = false): Notification {
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_director)
            .setContentTitle(notice?.title ?: "Director is working")
            .setContentText(notice?.text ?: "Starting…")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            // Shown at once rather than after Android's ten-second grace period for short jobs.
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(openApp(context, notice))
            .addAction(R.drawable.ic_stat_pause, "Pause", pauseAll(context))
            .setAllowSystemGeneratedContextualActions(false)
        subText(awake, downloading, testing)?.let(builder::setSubText)
        val progress = notice?.progress
        if (progress == null || progress.isPlanning) {
            builder.setProgress(0, 0, true)
        } else {
            builder.setProgress(progress.planned, progress.completed, false)
        }
        return builder.build()
    }

    /** Updates the shown notification, if the owner allows notifications at all. */
    fun post(context: Context, notification: Notification) {
        // On Android 12 and older this checks whether the app's notifications are switched on.
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        try {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
        } catch (_: SecurityException) {
            // Revoked between the check and the call; the service keeps running without it.
        }
    }

    private fun openApp(context: Context, notice: WorkNotice?): PendingIntent {
        val intent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        notice?.let { intent.putExtra(MainActivity.EXTRA_OBJECTIVE_ID, it.objectiveId.value) }
        return PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun stopChats(context: Context): PendingIntent {
        val intent = Intent(context, ObjectiveWorkService::class.java).setAction(ObjectiveWorkService.ACTION_STOP_CHATS)
        return PendingIntent.getService(context, 3, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun pauseAll(context: Context): PendingIntent {
        val intent = Intent(context, ObjectiveWorkService::class.java).setAction(ObjectiveWorkService.ACTION_PAUSE_ALL)
        return PendingIntent.getService(context, 1, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }
}
