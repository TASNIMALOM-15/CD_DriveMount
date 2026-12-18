package com.drivemount.app.work

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.FileProvider
import com.drivemount.app.MainActivity
import com.drivemount.app.R
import java.io.File

object TransferNotifications {

    const val CHANNEL_ID = "transfers"
    const val ONGOING_ID = 1001
    private const val SUMMARY_ID = 1002
    private const val OPEN_ID = 1003
    private const val SKIP_ID = 1004

    fun ensureChannel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.tr_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ),
        )
    }

    private fun openAppIntent(context: Context): PendingIntent = PendingIntent.getActivity(
        context,
        0,
        Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /** ট্যাপে accountId-এর path ফোল্ডার খুলে highlight পথের ফাইল/ফোল্ডার দেখানোর PendingIntent */
    fun openPathIntent(context: Context, accountId: Long, path: String, highlight: String): PendingIntent {
        val intent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .putExtra(MainActivity.EXTRA_ACCOUNT, accountId)
            .putExtra(MainActivity.EXTRA_PATH, path)
            .putExtra(MainActivity.EXTRA_HIGHLIGHT, highlight)
        return PendingIntent.getActivity(
            context,
            ("$accountId|$highlight").hashCode(),
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    /** নোটিফিকেশনের "Cancel" বাটন: নির্দিষ্ট কাজ বাতিল করে */
    fun cancelIntent(context: Context, taskId: Long): PendingIntent = PendingIntent.getBroadcast(
        context,
        taskId.toInt(),
        Intent(context, TransferCancelReceiver::class.java).putExtra(TransferCancelReceiver.EXTRA_ID, taskId),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /** চলমান ট্রান্সফারের নোটিফিকেশন (total অজানা হলে অনির্দিষ্ট বার) */
    fun ongoing(
        context: Context,
        title: String,
        text: String,
        done: Long,
        total: Long,
        /** ট্যাপে যে ফাইলে যাবে (null হলে শুধু অ্যাপ খোলে) */
        open: PendingIntent? = null,
        /** "Cancel" বাটনের কাজ (null হলে বাটন নেই) */
        cancel: PendingIntent? = null,
        /** একাধিক ফাইল চললে প্রতিটির এক লাইন (বড় করে খুললে সব দেখায়) */
        lines: List<String>? = null,
    ): Notification {
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_transfer)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open ?: openAppIntent(context))
        if (lines != null && lines.size > 1) {
            val st = NotificationCompat.InboxStyle().setBigContentTitle(title)
            val max = 8
            lines.take(max).forEach { st.addLine(it) }
            if (lines.size > max) st.setSummaryText("+${lines.size - max} more")
            builder.setStyle(st)
        }
        if (cancel != null) {
            builder.addAction(0, context.getString(R.string.cancel), cancel)
        }
        if (total > 0) {
            builder.setProgress(100, ((done * 100) / total).toInt().coerceIn(0, 100), false)
        } else {
            builder.setProgress(0, 0, true)
        }
        return builder.build()
    }

    private fun notifySafely(context: Context, id: Int, notification: Notification) {
        try {
            val manager = NotificationManagerCompat.from(context)
            if (manager.areNotificationsEnabled()) manager.notify(id, notification)
        } catch (_: SecurityException) {
            // নোটিফিকেশনের অনুমতি নেই; কাজ চলবে, শুধু বার্তা দেখা যাবে না
        }
    }

    fun update(context: Context, notification: Notification) = notifySafely(context, ONGOING_ID, notification)

    fun summary(context: Context, ok: Int, failed: Int, previewsLeft: Int = 0) {
        val base = if (failed == 0) {
            context.getString(R.string.tr_notif_done_ok, ok)
        } else {
            context.getString(R.string.tr_notif_done_mixed, ok, failed)
        }
        val text = if (previewsLeft > 0) context.getString(R.string.tr_notif_done_previews, base, previewsLeft) else base
        val n = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_transfer)
            .setContentTitle(context.getString(R.string.tr_notif_done_title))
            .setContentText(text)
            .setAutoCancel(true)
            .setContentIntent(openAppIntent(context))
            .build()
        notifySafely(context, SUMMARY_ID, n)
    }

    /**
     * Auto Skip: ক্লাউডে আগেই থাকা ফাইলের নোটিফিকেশন — থাম্বনেইল + নাম + আকার, "Auto Skip · Already uploaded", আর "Upload anyway" বাটন।
     * একসঙ্গে অনেক ফাইল skip হলে একটি নোটিফিকেশনই হালনাগাদ হয় ([more] = বাকি কয়টি)।
     */
    fun skipped(context: Context, taskId: Long, name: String, sizeText: String, thumb: android.graphics.Bitmap?, more: Int) {
        val anyway = PendingIntent.getBroadcast(
            context,
            taskId.toInt() xor 0x5C1F,
            Intent(context, TransferCancelReceiver::class.java)
                .putExtra(TransferCancelReceiver.EXTRA_ID, taskId)
                .putExtra(TransferCancelReceiver.EXTRA_UPLOAD_ANYWAY, true),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val title = context.getString(R.string.skip_title) + if (more > 0) " (+$more)" else ""
        val b = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_transfer)
            .setContentTitle(title)
            .setContentText("$name · $sizeText")
            .setSubText(context.getString(R.string.skip_subtitle))
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent(context))
            .addAction(0, context.getString(R.string.tr_upload_anyway), anyway)
        if (thumb != null) b.setLargeIcon(thumb)
        notifySafely(context, SKIP_ID, b.build())
    }

    fun clearSkip(context: Context) {
        runCatching { NotificationManagerCompat.from(context).cancel(SKIP_ID) }
    }

    /** সাধারণ "শেষ হয়েছে" নোটিফিকেশন (ট্যাপে অ্যাপ খোলে) */
    fun finished(context: Context, id: Int, title: String, text: String) {
        val n = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_transfer)
            .setContentTitle(title)
            .setContentText(text)
            .setAutoCancel(true)
            .setContentIntent(openAppIntent(context))
            .build()
        notifySafely(context, id, n)
    }

    /** ডাউনলোড হওয়া ফাইল খোলার নোটিফিকেশন */
    fun openFile(context: Context, file: File, mime: String) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val view = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val pending = PendingIntent.getActivity(
            context,
            file.name.hashCode(),
            view,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val n = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_transfer)
            .setContentTitle(file.name)
            .setContentText(context.getString(R.string.tr_notif_tap_open))
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()
        notifySafely(context, OPEN_ID, n)
    }
}
