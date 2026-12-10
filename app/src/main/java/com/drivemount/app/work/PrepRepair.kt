package com.drivemount.app.work

import android.content.Context
import androidx.work.Constraints
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.drivemount.app.DriveMountApp
import com.drivemount.app.data.meta.META_DIR
import com.drivemount.app.data.meta.ThumbMetaReader
import java.io.File

/**
 * থাম্বনেইল ও seek-sheet বাধ্যতামূলক করার "গ্যারান্টি" স্তর।
 *
 * আপলোডের সময় থাম্বনেইল বানানো সময়সীমা/ব্যস্ততার কারণে মাঝে মাঝে বাদ পড়ত (ভাঙা মেটাডেটা, ২৫ সেকেন্ডের সীমা, প্রস্তুতির লাইন ভরা, অ্যাপ বন্ধ)।
 * এখন প্রতিটি সফল আপলোড এখানে নথিভুক্ত হয় (ডিস্কে, তাই অ্যাপ মারা গেলেও হারায় না)। কর্মী শেষে যা বাকি
 * (থাম্বনেইল বা ভিডিওর seek-sheet নেই) সেগুলো ক্লাউড থেকে স্ট্রিম করে বানানোর কাজ [SelectionPrepWorker]-এ দেওয়া হয়,
 * যা প্রতিটি ফাইলের জন্য আবার চেষ্টা করে ও আটকে গেলে ছাড়ে না, পরের ফাইলে যায়।
 */
object PrepRepair {

    private val lock = Any()
    private const val FILE = "prep_pending.tsv"

    private fun file(ctx: Context) = File(ctx.filesDir, FILE)

    /** একটি আপলোড-হওয়া ফাইল নথিভুক্ত (শুধু ক্লাউড গন্তব্য; থাম্বনেইল-যোগ্য ধরন) */
    fun record(ctx: Context, dstFs: String, dstPath: String, size: Long) {
        if (!dstFs.endsWith(":") || dstFs.startsWith("/")) return
        val name = dstPath.substringAfterLast('/')
        val app = ctx.applicationContext as DriveMountApp
        if (!app.sidecar.supports(name)) return
        if (dstPath.split('/').any { it == META_DIR || it.startsWith(".dm") }) return
        synchronized(lock) {
            runCatching { file(ctx).appendText("$dstFs\t$dstPath\t$size\n") }
        }
    }

    private fun needs(app: DriveMountApp, remote: String, path: String, size: Long): Boolean {
        val name = path.substringAfterLast('/')
        val sidecar = app.sidecar
        if (!sidecar.isComplete(remote, path, size, name)) return true
        val isVideo = ThumbMetaReader.isMedia(name) && !ThumbMetaReader.isImage(name)
        return isVideo && size > 0 && !app.seekSheets.has(remote, path, size) && !app.seekSheets.isNone(remote, path, size)
    }

    /**
     * নথিভুক্ত ফাইলগুলোর মধ্যে যেগুলোর থাম্বনেইল/seek-sheet এখনো নেই সেগুলোর জন্য (অ্যাকাউন্ট-প্রতি একটি) প্রস্তুতির কাজ চালু করে।
     * নথি খালি করে দেয়; বাকি না থাকলে কিছু করে না।
     */
    suspend fun enqueueAll(ctx: Context) {
        val app = ctx.applicationContext as DriveMountApp
        val lines = synchronized(lock) {
            val f = file(ctx)
            if (!f.exists()) return
            val l = runCatching { f.readLines() }.getOrDefault(emptyList())
            f.delete()
            l
        }
        if (lines.isEmpty()) return
        // fs ("dmabc:") -> বাকি ফাইলের পথ
        val byFs = LinkedHashMap<String, LinkedHashSet<String>>()
        for (line in lines) {
            val p = line.split('\t')
            if (p.size < 3) continue
            val size = p[2].toLongOrNull() ?: continue
            if (needs(app, p[0].removeSuffix(":"), p[1], size)) byFs.getOrPut(p[0]) { LinkedHashSet() }.add(p[1])
        }
        if (byFs.isEmpty()) return
        val accounts = runCatching { app.database.accountDao().getAll() }.getOrNull() ?: return
        for ((fs, paths) in byFs) {
            val acc = accounts.firstOrNull { it.remoteName == fs.removeSuffix(":") } ?: continue
            val name = "selprep-fix-${System.nanoTime()}.txt"
            File(ctx.cacheDir, name).writeText(paths.joinToString("\n") { "F\t$it" })
            val req = OneTimeWorkRequestBuilder<SelectionPrepWorker>()
                .setInputData(workDataOf(SelectionPrepWorker.KEY_ACCOUNT to acc.id, SelectionPrepWorker.KEY_LIST to name))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(ctx).enqueue(req)
        }
    }
}
