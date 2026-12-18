package com.drivemount.app.work

import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.drivemount.app.DriveMountApp
import com.drivemount.app.engine.TransferTuning
import com.drivemount.app.R
import com.drivemount.app.data.meta.SidecarEntry
import com.drivemount.app.data.transfer.TransferRepository
import com.drivemount.app.data.transfer.NewTransfer
import com.drivemount.app.data.transfer.SkipNotice
import com.drivemount.app.data.transfer.OpenRequest
import com.drivemount.app.data.transfer.TransferEntity
import com.drivemount.app.data.transfer.TransferStatus
import com.drivemount.app.engine.GroupStats
import com.drivemount.app.engine.fsJoin
import com.drivemount.app.engine.guessMime
import com.drivemount.app.ui.components.formatBytes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import com.drivemount.app.data.transfer.TransferStage
import kotlinx.coroutines.cancel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentSkipListSet
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.io.File
import java.io.IOException

/**
 * ট্রান্সফারের লাইনের কর্মী: একটার পর একটা কাজ চালায়, অগ্রগতি ডাটাবেস ও নোটিফিকেশনে জানায়।
 * foreground হিসেবে চলে, তাই অ্যাপ ব্যাকগ্রাউন্ডে গেলেও কাজ চলতে থাকে।
 */
class TransferWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    private enum class Outcome { DONE, FAILED, CANCELLED, SKIPPED, EXPANDED }

    private class UserCancelled : Exception()

    /** প্রতিটি কাজের শেষ ত্রুটি (একসঙ্গে অনেক কাজ চলে, তাই একটি শেয়ার্ড ভ্যারিয়েবল চলে না) */
    private val errors = ConcurrentHashMap<Long, String>()

    private companion object {
        const val MAX_SLOTS = 8
        const val VERIFY_FAILED = "Upload verification failed"
        const val MAX_AUTO_RETRIES = 5
        const val MAX_NET_WAIT_MS = 15L * 60 * 1000

        /** একটি ফাইলের থাম্বনেইল/সিক-শিট/আইকনে সর্বোচ্চ সময়: ভাঙা ভিডিওতে MediaMetadataRetriever আটকে গেলেও লাইন থামে না */
        const val SIDE_FILE_TIMEOUT_MS = 25_000L
        /** আপলোড শেষে একটি ফাইলের পেছনের প্রস্তুতির মোট সময় (গেটের অপেক্ষাসহ) */
        const val SIDE_TOTAL_MS = 3L * 60 * 1000
        /** ফোল্ডারের সব ফাইলের প্রস্তুতির মোট সময় */
        const val SIDE_DIR_TOTAL_MS = 15L * 60 * 1000
        /** কর্মী শেষ হওয়ার আগে বাকি প্রস্তুতির জন্য সর্বোচ্চ অপেক্ষা */
        const val SIDE_DRAIN_MS = 3L * 60 * 1000
        /** প্রস্তুতির লাইন এর বেশি জমলে নতুন ফাইলের থাম্বনেইল এখন বানানো হয় না (ডিস্ক ভরা ঠেকাতে); Backfill পরে বানাবে */
        const val MAX_SIDE_BACKLOG = 12
    }

    /** থাম্বনেইল বানানো একসঙ্গে সর্বোচ্চ ২টি (CPU/মেমরি), আপলোডকে ধীর করে না */
    private val sideGate = Semaphore(2)

    /** অস্থায়ী কপি বানানো একসঙ্গে সর্বোচ্চ ২টি (ডিস্ক-I/O ও জায়গা) */
    private val stageGate = Semaphore(2)

    /** থাম্বনেইল ইত্যাদির কাজের জায়গা: কর্মীর লাইন থেকে আলাদা, তাই কোনো ফাইল আটকে গেলে আপলোড আটকায় না */
    private val sideScope = CoroutineScope(
        SupervisorJob() + java.util.concurrent.Executors.newCachedThreadPool { r ->
            // কম অগ্রাধিকারের থ্রেড: থাম্বনেইল/seek-sheet আপলোড ও এনক্রিপশনের CPU কাড়ে না
            Thread {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                r.run()
            }.apply { isDaemon = true }
        }.asCoroutineDispatcher(),
    )

    /** আপলোড-শেষের পরের প্রস্তুতি-কমিট কাজগুলো */
    private val finalizers: MutableSet<Job> = ConcurrentHashMap.newKeySet()

    /** এখন যেসব কাজ চলছে (নোটিফিকেশনে সামনের কাজ ও মোট সংখ্যা দেখাতে) ও তাদের অগ্রগতি */
    private val active = ConcurrentSkipListSet<Long>()
    private val progress = ConcurrentHashMap<Long, Pair<Long, Long>>()
    private val names = ConcurrentHashMap<Long, String>()
    private val stageText = ConcurrentHashMap<Long, String>()
    @Volatile private var lastPostMs = 0L
    private val inFlight = AtomicInteger(0)

    private fun isRetryable(error: String?): Boolean {
        val e = error?.lowercase() ?: return false
        return VERIFY_FAILED.lowercase() in e || listOf(
            "timeout", "timed out", "connection", "no such host", "network", "unreachable", "eof", "reset by peer",
            "broken pipe", "temporarily", "dial tcp", "tls", "502", "503", "504",
        ).any { it in e }
    }

    private fun online(): Boolean {
        val cm = applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    /** নেট ফিরলে (সর্বোচ্চ ১৫ মিনিট অপেক্ষা) true */
    private suspend fun awaitNetwork(): Boolean {
        var waited = 0L
        while (!online()) {
            if (waited >= MAX_NET_WAIT_MS) return false
            delay(3_000); waited += 3_000
        }
        return true
    }

    private val repo get() = (applicationContext as DriveMountApp).transferRepository
    private val sidecar get() = (applicationContext as DriveMountApp).sidecar
    private val fileDates get() = (applicationContext as DriveMountApp).fileDates

    override suspend fun getForegroundInfo(): ForegroundInfo =
        foreground(applicationContext.getString(R.string.tr_notif_title), "", 0L, 0L)

    private fun foreground(title: String, text: String, done: Long, total: Long): ForegroundInfo {
        val notification = TransferNotifications.ongoing(applicationContext, title, text, done, total)
        return if (Build.VERSION.SDK_INT >= 29) {
            ForegroundInfo(
                TransferNotifications.ONGOING_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            ForegroundInfo(TransferNotifications.ONGOING_ID, notification)
        }
    }

    /** লাইন থেকে একটি কাজ নেয়; অন্য কর্মী আগে নিয়ে নিলে পরেরটা চেষ্টা করে */
    private suspend fun claimNext(): TransferEntity? {
        val dao = repo.dao
        repeat(8) {
            val t = dao.nextQueued() ?: return null
            if (dao.claim(t.id) == 1) return t
        }
        return null
    }

    /** [done] হওয়া (বা [limitMs] পেরোনো) পর্যন্ত অপেক্ষা করে true; এর মধ্যে নতুন কাজ লাইনে এলে সঙ্গে সঙ্গে false */
    private suspend fun awaitUnlessQueued(limitMs: Long, done: () -> Boolean): Boolean {
        var waited = 0L
        while (repo.dao.nextQueued() == null) {
            if (done() || waited >= limitMs) return true
            delay(250); waited += 250
        }
        return false
    }

    override suspend fun doWork(): Result {
        // ব্যাকগ্রাউন্ড থেকে শুরু হলে সিস্টেম foreground মোড না-ও দিতে পারে; তখনও কাজ চলবে
        runCatching { setForeground(getForegroundInfo()) }

        val dao = repo.dao
        dao.resetRunning()
        com.drivemount.app.data.meta.SidecarGate.uploadsActive = true

        val ok = AtomicInteger()
        val failed = AtomicInteger()
        val autoRetries = ConcurrentHashMap<Long, Int>()
        try {
            // থাম্বনেইল কমিট বা ফোল্ডার-প্যাক লেখার অপেক্ষার মধ্যে নতুন কাজ এলে সঙ্গে সঙ্গে আবার আপলোডে ফেরা
            var flush: Job? = null
            do {
                // সর্বোচ্চ ৮টি "স্লট" সবসময় তৈরি; কতগুলো কাজ করবে তা প্রতিবার সেটিং থেকে পড়া হয়, তাই Settings-এ
                // "Files at the same time" বদলালে চলমান লাইনেও সঙ্গে সঙ্গে খাটে (আগে শুধু কর্মী শুরুর সময় একবার পড়া হতো)
                coroutineScope {
                    repeat(MAX_SLOTS) { slot ->
                        launch {
                            while (true) {
                                if (slot >= TransferTuning.parallelFiles(applicationContext)) {
                                    if (inFlight.get() == 0 && dao.nextQueued() == null) break
                                    delay(400)
                                    continue
                                }
                                val task = claimNext()
                                if (task == null) {
                                    // অন্য কর্মীর ব্যর্থ কাজ আবার লাইনে ফিরতে পারে, তাই সবাই ফাঁকা হলেই থামা
                                    if (inFlight.get() == 0 && dao.nextQueued() == null) break
                                    delay(300)
                                    continue
                                }
                                inFlight.incrementAndGet()
                                try {
                                    when (runTask(task)) {
                                        Outcome.DONE -> ok.incrementAndGet()
                                        Outcome.FAILED -> {
                                            // নেট-সংক্রান্ত/যাচাই-ব্যর্থ হলে ব্যবহারকারীকে ব্যর্থ না দেখিয়ে নেট ফেরার অপেক্ষায় আবার লাইনে
                                            val n = (autoRetries[task.id] ?: 0) + 1
                                            if (n <= MAX_AUTO_RETRIES && isRetryable(errors[task.id]) && awaitNetwork()) {
                                                autoRetries[task.id] = n
                                                dao.setStatus(task.id, TransferStatus.QUEUED, null, null)
                                                delay(minOf(2_000L * n, 10_000L))
                                            } else {
                                                failed.incrementAndGet()
                                                markProfileFailed(task, errors[task.id])
                                            }
                                        }
                                        Outcome.SKIPPED -> ok.incrementAndGet()
                                        Outcome.CANCELLED, Outcome.EXPANDED -> Unit
                                    }
                                } finally {
                                    inFlight.decrementAndGet()
                                }
                            }
                        }
                    }
                }
                if (!awaitUnlessQueued(SIDE_DRAIN_MS) { finalizers.isEmpty() }) continue
                // লাইন ফাঁকা: আপলোড হওয়া APK-গুলোর আইকন ক্লাউডের ফোল্ডার-প্যাকে লেখা (ফোল্ডার-প্রতি একবার)
                com.drivemount.app.data.meta.SidecarGate.uploadsActive = false
                if (flush?.isActive != true) flush = sideScope.launch { runCatching { sidecar.flushPending() } }
                awaitUnlessQueued(Long.MAX_VALUE) { flush?.isCompleted == true }
                com.drivemount.app.data.meta.SidecarGate.uploadsActive = true
            } while (dao.nextQueued() != null)
            flush?.join()
        } finally {
            com.drivemount.app.data.meta.SidecarGate.uploadsActive = false
            withContext(NonCancellable) {
                finalizers.toList().forEach { it.cancel() }
                sideScope.cancel()
            }
        }
        // থাম্বনেইল/seek-sheet বাধ্যতামূলক: যা এখনো বানানো হয়নি তা ক্লাউড থেকে স্ট্রিম করে বানানোর কাজে দেওয়া
        runCatching { PrepRepair.enqueueAll(applicationContext) }
        if (ok.get() + failed.get() > 0) {
            // রিপোর্ট: কতগুলো ফাইল হলো, কতগুলো ব্যর্থ, আর কতগুলো প্রিভিউ ক্লাউডে যেতে বাকি
            val left = runCatching { sidecar.backlog().total }.getOrDefault(0)
            TransferNotifications.summary(applicationContext, ok.get(), failed.get(), left)
        }
        cleanOldCache()
        return Result.success()
    }

    /** একটি ফাইলের আপলোড-পূর্ব প্রস্তুতির ফল: শুধু দ্রুত কাজ (অস্থায়ী কপি + তারিখ)। থাম্বনেইল আপলোডের পাশাপাশি হয় */
    private class Prep(
        val srcFs: String,
        val srcPath: String,
        val takenMs: Long?,
        val upSize: Long,
    )

    /** থাম্বনেইল/আইকন/seek sheet/জিপ-তালিকার ফল */
    private class Side(val entry: SidecarEntry?, val zip: ByteArray?, val zipSize: Long)

    private fun stageLabel(stage: Int): String = applicationContext.getString(
        when (stage) {
            TransferStage.THUMB -> R.string.tr_stage_thumb
            TransferStage.SEEK -> R.string.tr_stage_seek
            TransferStage.FAST -> R.string.tr_stage_fast
            TransferStage.UPLOAD -> R.string.tr_stage_upload
            else -> R.string.tr_stage_working
        },
    )

    /** নোটিফিকেশন: সামনের কাজের শিরোনাম/অগ্রগতি, আর বড় করলে চলমান সব ফাইলের তালিকা (নাম + %) */
    private fun post(task: TransferEntity, text: String, done: Long, total: Long) {
        stageText[task.id] = text
        val now = SystemClock.elapsedRealtime()
        if (now - lastPostMs < 700L && active.size > 1) return // একাধিক ফাইল: নোটিফিকেশন ঝিলমিল এড়াতে
        lastPostMs = now
        val ids = active.toList()
        if (ids.isEmpty()) return
        val front = ids.first()
        val more = ids.size - 1
        var d = done
        var t = total
        if (front != task.id) { val pr = progress[front]; d = pr?.first ?: 0L; t = pr?.second ?: 0L }
        if (more > 0) {
            d = 0L; t = 0L
            for (id in ids) progress[id]?.let { d += it.first; t += it.second }
        }
        val frontName = names[front] ?: task.name
        val title = if (more > 0) "$frontName (+$more)" else frontName
        val lines = if (more > 0) ids.map { id ->
            val pr = progress[id]
            val pct = if (pr != null && pr.second > 0) " · ${(pr.first * 100 / pr.second).toInt().coerceIn(0, 100)}%" else (stageText[id]?.let { " · $it" } ?: "")
            (names[id] ?: "…") + pct
        } else null
        TransferNotifications.update(
            applicationContext,
            TransferNotifications.ongoing(
                applicationContext, title, if (front == task.id) text else (stageText[front] ?: text), d, t,
                cancel = TransferNotifications.cancelIntent(applicationContext, front),
                lines = lines,
            ),
        )
    }

    /** ধাপ জানানো: UI-তে সবসময়; নোটিফিকেশনে শুধু এখন যে ফাইল সামনে চলছে তার জন্য */
    private fun reportStage(task: TransferEntity, stage: Int, notify: Boolean) {
        repo.setStage(task.id, stage)
        if (notify) post(task, stageLabel(stage), 0L, 0L)
    }

    /** প্রস্তুতি চলাকালে Cancel চাপলে প্রায় সঙ্গে সঙ্গে থামে */
    private suspend fun prepareCancellable(task: TransferEntity): Prep = try {
        coroutineScope {
            val d = async(Dispatchers.IO) { prepareTask(task, true) }
            val watcher = launch {
                while (true) {
                    delay(100)
                    if (task.id in repo.cancelRequested) { d.cancel(); throw UserCancelled() }
                }
            }
            try { d.await() } finally { watcher.cancel() }
        }
    } catch (e: CancellationException) {
        // ব্যবহারকারী বাতিল করেছেন (কর্মী নিজে বাতিল হয়নি) হলে সাধারণ "বাতিল" হিসেবে ধরা
        if (task.id in repo.cancelRequested && currentCoroutineContext().isActive) throw UserCancelled() else throw e
    }

    /** শুধু দ্রুত অংশ: বাছাই করা ফাইলের অস্থায়ী কপি ও তারিখ। ভারী কাজ (থাম্বনেইল ইত্যাদি) এখানে নেই, তাই আপলোড দেরি হয় না */
    private suspend fun prepareTask(task: TransferEntity, notify: Boolean = false): Prep {
        reportStage(task, TransferStage.WORKING, notify)
        var srcFs = task.srcFs
        var srcPath = task.srcPath
        var takenMs: Long? = null
        var upSize = -1L
        if (task.sourceUri != null) {
            // সব-ফাইল-অ্যাক্সেস থাকলে আসল ফাইল সরাসরি আপলোড: অস্থায়ী কপি নেই, আপলোড তখনই শুরু (move হলে নয়, নইলে আসলটি মুছত)
            val direct = if (!task.move) DirectSource.resolve(applicationContext, Uri.parse(task.sourceUri)) else null
            if (direct != null) {
                val taken = com.drivemount.app.data.meta.FileDates.fromMedia(direct)
                // তোলার তারিখ ফাইলের তারিখ থেকে আলাদা হলে আগের মতো কপি-পথে (আসল ফাইলের তারিখ বদলানো হবে না)
                if (taken == null || kotlin.math.abs(taken - direct.lastModified()) < 60_000L) {
                    return Prep(
                        direct.parentFile?.absolutePath ?: "/",
                        direct.name,
                        taken ?: direct.lastModified().takeIf { it > 0 },
                        direct.length(),
                    )
                }
            }
            val staged = stageGate.withPermit { stageUpload(task) }
            srcFs = staged.parentFile?.absolutePath ?: throw IOException("Could not prepare the file")
            srcPath = staged.name
            // অস্থায়ী কপির তারিখ হতো "এখন"; আসল তারিখ বের করে বসানো, যাতে ক্লাউডেও তোলার তারিখই থাকে (rclone ফাইলের তারিখ রাখে)
            takenMs = com.drivemount.app.data.meta.FileDates.fromMedia(staged)
                ?: com.drivemount.app.data.meta.FileDates.fromUri(applicationContext, Uri.parse(task.sourceUri))
            takenMs?.let { staged.setLastModified(it) }
            upSize = staged.length()
        } else if (!task.isDir) {
            localFileOf(srcFs, srcPath)?.let { f ->
                takenMs = com.drivemount.app.data.meta.FileDates.fromMedia(f) ?: f.lastModified().takeIf { it > 0 }
                upSize = f.length()
            }
        }
        if (task.id in repo.cancelRequested) throw UserCancelled()
        return Prep(srcFs, srcPath, takenMs, upSize)
    }

    /**
     * সময়সীমা বাঁধা কাজ: [ms]-এর মধ্যে না শেষ হলে null দেয় ও [abort] জ্বালিয়ে দেয়।
     * কাজটি আলাদা [sideScope]-এ চলে, তাই MediaMetadataRetriever-এর মতো বন্ধ-না-হওয়া native কলও কলারকে আটকে রাখতে পারে না।
     */
    private suspend fun <T> timeboxed(ms: Long, block: suspend (abort: AtomicBoolean) -> T): T? {
        val abort = AtomicBoolean(false)
        val d = sideScope.async { block(abort) }
        return try {
            val r = withTimeoutOrNull(ms) { d.await() }
            if (r == null) { abort.set(true); d.cancel() }
            r
        } catch (e: CancellationException) {
            abort.set(true); d.cancel()
            throw e
        } catch (_: Throwable) {
            null
        }
    }

    /** একটি ফাইলের থাম্বনেইল/seek sheet/APK আইকন/জিপ-তালিকা; কখনো ছুড়ে ফেলে না, সময়সীমা আছে */
    private suspend fun buildSide(task: TransferEntity, srcFs: String, srcPath: String): Side? {
        val f = localFileOf(srcFs, srcPath) ?: return null
        val wantSide = sidecar.supports(task.name)
        val wantZip = task.name.endsWith(".zip", ignoreCase = true)
        if (!wantSide && !wantZip) return null
        return sideGate.withPermit {
            if (task.id in repo.cancelRequested || !f.exists()) null else {
                val entry = if (wantSide) {
                    timeboxed(SIDE_FILE_TIMEOUT_MS) { abort ->
                        sidecar.prepare(
                            f,
                            onStage = {},
                            cancelled = { abort.get() || task.id in repo.cancelRequested },
                        )
                    }
                } else null
                var zip: ByteArray? = null
                var zipSize = 0L
                if (wantZip && f.exists()) {
                    zipSize = f.length()
                    zip = timeboxed(SIDE_FILE_TIMEOUT_MS * 2) { _ ->
                        (applicationContext as DriveMountApp).zipIndex.buildFromFile(f)
                    }
                }
                if (entry == null && zip == null) null else Side(entry, zip, zipSize)
            }
        }
    }

    /** আপলোড সফল হলে: ফাইলের প্রস্তুতি শেষ হওয়া পর্যন্ত (সময়সীমায়) পেছনে অপেক্ষা করে কমিট; কর্মীর লাইন আটকায় না */
    private fun handOffFile(task: TransferEntity, job: Deferred<Side?>) {
        val fin = sideScope.launch {
            val s = try { withTimeoutOrNull(SIDE_TOTAL_MS) { job.await() } } catch (_: CancellationException) { null } catch (_: Throwable) { null }
            if (s == null) job.cancel()
            try {
                s?.entry?.let { e -> runCatching { sidecar.commit(task.dstFs, task.dstPath, e) } }
                s?.zip?.let { b -> runCatching { (applicationContext as DriveMountApp).zipIndex.storeAndUpload(task.dstFs, task.dstPath, s.zipSize, b) } }
            } finally {
                // এই কাজের অস্থায়ী কপি এতক্ষণ থাম্বনেইলের জন্য রাখা ছিল
                File(applicationContext.cacheDir, "upload/${task.id}").deleteRecursively()
            }
        }
        finalizers += fin
        fin.invokeOnCompletion { finalizers -= fin }
    }

    /** ফোল্ডার-আপলোড শেষে: যতগুলো ফাইলের প্রস্তুতি হয়েছে সেগুলো কমিট; বাকিগুলো পরে Backfill-এ */
    private fun handOffDir(task: TransferEntity, job: Deferred<Unit>, items: MutableList<DirItem>) {
        val fin = sideScope.launch {
            val done = try { withTimeoutOrNull(SIDE_DIR_TOTAL_MS) { job.await(); true } } catch (_: CancellationException) { null } catch (_: Throwable) { null }
            if (done == null) job.cancel()
            val snapshot = synchronized(items) { items.toList() }
            val zipIndex = (applicationContext as DriveMountApp).zipIndex
            for (it2 in snapshot) {
                it2.entry?.let { e -> runCatching { sidecar.commit(task.dstFs, it2.dstPath, e) } }
                it2.zip?.let { b -> runCatching { zipIndex.storeAndUpload(task.dstFs, it2.dstPath, it2.size, b) } }
            }
        }
        finalizers += fin
        fin.invokeOnCompletion { finalizers -= fin }
    }

    private class DirItem(val dstPath: String, val size: Long, val entry: SidecarEntry?, val zip: ByteArray?)

    /**
     * ফোল্ডার আপলোডের প্রতিটি ফাইলের থাম্বনেইল, seek-sheet, APK আইকন ও জিপের ফোল্ডার-ট্রী বানানো — আপলোডের সঙ্গে পাশাপাশি।
     * আগে এটা আপলোডের আগে/পরে একটা একটা করে চলত, তাই হাজার ভিডিওতে আপলোড শুরুই হতো না বা মাঝপথে আটকাত।
     * এখন: একসঙ্গে ২টি, প্রতি ফাইলে সময়সীমা, ফাইল সরে গেলে (move) বাদ। যেগুলোর ক্লাউড-তথ্য আগেই আছে সেগুলো বাদ।
     * ফল [collect]-এ জমে; আপলোড শেষে কমিট হয়।
     */
    private suspend fun dirSidecars(task: TransferEntity, root: File, collect: MutableList<DirItem>, allowFast: Boolean) {
        val remote = task.dstFs.removeSuffix(":")
        val base = task.dstPath.trim('/')
        val zipIndex = (applicationContext as DriveMountApp).zipIndex
        val files = withContext(Dispatchers.IO) {
            root.walkTopDown().onEnter { !it.name.startsWith(".dm") }.filter { it.isFile }.toList()
        }.sortedBy { it.path } // rclone-ও নামের ক্রমে পাঠায়, তাই move-এ ফাইল মুছে যাওয়ার আগে ধরা সহজ
        coroutineScope {
            for (f in files) {
                val isZip = f.name.endsWith(".zip", ignoreCase = true)
                val sup = sidecar.supports(f.name)
                if (!sup && !isZip) continue
                launch {
                    sideGate.withPermit {
                        if (task.id !in repo.cancelRequested && f.exists()) {
                            val rel = f.relativeTo(root).path.replace('\\', '/')
                            val dstPath = if (base.isEmpty()) rel else "$base/$rel"
                            val size = f.length()
                            if (sup && !sidecar.isComplete(remote, dstPath, size, f.name)) {
                                val entry = timeboxed(SIDE_FILE_TIMEOUT_MS) { abort ->
                                    sidecar.prepare(
                                        f,
                                        onStage = {},
                                        cancelled = { abort.get() || task.id in repo.cancelRequested },
                                        allowFast = allowFast,
                                    )
                                }
                                if (entry != null) collect += DirItem(dstPath, size, entry, null)
                            }
                            if (isZip && f.exists() && !zipIndex.has(task.dstFs, dstPath, size)) {
                                val b = timeboxed(SIDE_FILE_TIMEOUT_MS * 2) { _ -> zipIndex.buildFromFile(f) }
                                if (b != null) collect += DirItem(dstPath, size, null, b)
                            }
                        }
                    }
                }
            }
        }
    }

    // ---------------- Auto Skip, ফোল্ডার-ভাঙা, sync-ফল ----------------

    private val profileFailed = ConcurrentHashMap<Long, String>()

    private fun markProfileFailed(task: TransferEntity, error: String?) {
        val pid = task.profileId ?: return
        if (task.isDir) return
        profileFailed[pid] = error ?: "Failed"
    }

    /** Sync প্রোফাইলের শেষ ফল: ফোল্ডার-কাজ আগের মতো; আলাদা ফাইল-কাজ হলে সব শেষ হলে একবার (ব্যর্থ থাকলে FAILED) */
    private suspend fun finishProfile(task: TransferEntity, outcome: Outcome, error: String?, now: Long) {
        val pid = task.profileId ?: return
        val sync = repo.syncDao
        if (task.isDir) { sync.setResult(pid, now, outcome.name, error); return }
        when (outcome) {
            Outcome.FAILED -> if (!isRetryable(error)) {
                profileFailed[pid] = error ?: "Failed"
                sync.setResult(pid, now, Outcome.FAILED.name, error)
            }
            Outcome.DONE, Outcome.SKIPPED -> if (repo.dao.countActiveForProfile(pid) == 0) {
                val err = profileFailed[pid]
                sync.setResult(pid, now, if (err != null) Outcome.FAILED.name else Outcome.DONE.name, err)
            }
            else -> Unit
        }
    }

    private fun isLocalFs(fs: String) = fs.startsWith("/") || fs.endsWith(":/")

    /** আপলোডের উৎস-ফাইলের আকার (জানা না গেলে null → Auto Skip হবে না) */
    private suspend fun sourceSize(task: TransferEntity): Long? = withContext(Dispatchers.IO) {
        when {
            task.sourceUri != null -> runCatching {
                applicationContext.contentResolver.query(Uri.parse(task.sourceUri), arrayOf(android.provider.OpenableColumns.SIZE), null, null, null)
                    ?.use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null }
            }.getOrNull()
            isLocalFs(task.srcFs) -> localFileOf(task.srcFs, task.srcPath)?.length()
            else -> runCatching { repo.api.stat(task.srcFs, task.srcPath)?.takeIf { !it.isDir }?.size }.getOrNull()
        }
    }

    /**
     * ক্লাউডে একই নাম ও একই আকারের ফাইল আগেই আছে কি? থাকলে কাজটি "SKIPPED" হয়: অস্থায়ী কপি, থাম্বনেইল, আপলোড কিছুই হয় না।
     * শুধু নাম + আকার মেলানো হয় (হ্যাশ/তারিখ নয়), নামে অক্ষরের ছোট-বড় হাতও ধরা হয়: "abcd.mp4" আর "abcd_(1).MP4" আলাদা ফাইল।
     * "Upload anyway" চাপা কাজে ([TransferRepository.forceUpload]) এই যাচাই হয় না।
     */
    private suspend fun alreadyUploaded(task: TransferEntity): Boolean {
        if (task.isDir || task.openWhenDone || task.mirror || task.move || !isCloudDst(task)) return false
        if (repo.forceUpload.remove(task.id)) return false
        val srcSize = sourceSize(task) ?: return false
        val dstName = task.dstPath.substringAfterLast('/')
        val remote = runCatching { repo.api.stat(task.dstFs, task.dstPath) }.getOrNull() ?: return false
        if (remote.isDir || remote.name != dstName || remote.size != srcSize) return false

        val id = task.id
        val now = System.currentTimeMillis()
        withContext(NonCancellable) {
            repo.dao.setStatus(id, TransferStatus.SKIPPED, null, now)
            repo.dao.setSize(id, srcSize)
            val localSrc = when {
                task.sourceUri != null -> null
                isLocalFs(task.srcFs) -> if (task.srcFs.endsWith(":/")) "/" + task.srcPath else File(task.srcFs, task.srcPath).absolutePath
                else -> null
            }
            repo.postSkip(SkipNotice(id, dstName, srcSize, task.sourceUri, localSrc))
            runCatching { postSkipNotification(task, dstName, srcSize, localSrc) }
            finishProfile(task, Outcome.SKIPPED, null, now)
            release(id, "dm-$id")
            repo.emitFinished()
        }
        return true
    }

    private suspend fun postSkipNotification(task: TransferEntity, name: String, size: Long, localSrc: String?) {
        val thumb = withContext(Dispatchers.IO) {
            val mime = guessMime(name)
            val kind = when { mime.startsWith("video/") -> true; mime.startsWith("image/") -> false; else -> null }
            if (kind == null) null else com.drivemount.app.ui.browser.LocalThumbs.load(applicationContext, task.sourceUri, localSrc, kind, 160)
        }
        val more = (repo.skips.value.size - 1).coerceAtLeast(0)
        TransferNotifications.skipped(applicationContext, task.id, name, formatBytes(size), thumb, more)
    }

    /**
     * কপি/sync-এর ফোল্ডার-কাজকে ভেতরের প্রতিটি ফাইলের আলাদা কাজে ভাঙে (Upload files-এর মতো অভিজ্ঞতা)।
     * "Move" ও "Mirror" আগের মতো একটি ফোল্ডার-কাজ থাকে (মোছা/মেলানোর যুক্তি rclone-এর হাতে)।
     * তালিকা না পেলে বা ফোল্ডার ফাঁকা হলে false (তখন আগের ফোল্ডার-কাজ)।
     */
    private suspend fun expandDir(task: TransferEntity): Boolean {
        if (!task.isDir || task.move || task.mirror || task.openWhenDone || task.sourceUri != null) return false
        val files = try {
            repo.api.listFilesRecursive(task.srcFs, task.srcPath)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return false
        }
        val prefix = task.srcPath.trim('/').let { if (it.isEmpty()) "" else "$it/" }
        val base = task.dstPath.trim('/')
        val items = files.mapNotNull { e ->
            val rel = when {
                prefix.isEmpty() -> e.path
                e.path.startsWith(prefix) -> e.path.substring(prefix.length)
                else -> return@mapNotNull null
            }
            if (rel.isEmpty() || rel.split('/').any { it.startsWith(".dm") }) return@mapNotNull null
            NewTransfer(
                name = e.name,
                isDir = false,
                move = false,
                srcFs = task.srcFs,
                srcPath = e.path,
                dstFs = task.dstFs,
                dstPath = if (base.isEmpty()) rel else "$base/$rel",
                profileId = task.profileId,
            )
        }
        if (items.isEmpty()) return false
        repo.enqueue(items)
        repo.dao.delete(task.id)
        return true
    }

    /** ফোল্ডার-কাজ (Move/Mirror) শেষে গন্তব্যের থাম্বনেইল-যোগ্য ফাইলগুলো গ্যারান্টির নথিতে তোলা */
    private suspend fun recordDirUploads(task: TransferEntity) {
        val files = repo.api.listFilesRecursive(task.dstFs, task.dstPath)
        for (e in files) {
            val size = e.size ?: continue
            PrepRepair.record(applicationContext, task.dstFs, e.path, size)
        }
    }

    private fun isCloudDst(t: TransferEntity) = t.dstFs.endsWith(":") && !t.dstFs.startsWith("/")

    private fun localPathOf(fs: String, path: String): File? = when {
        fs.startsWith("/") -> File(fs, path)
        fs.endsWith(":/") -> File("/$path")
        else -> null
    }

    /**
     * ফোন থেকে ফোনে কপি/সরানো: rclone, থাম্বনেল, moov ছাড়াই সরাসরি।
     * সরানো = rename (একই ড্রাইভে মিলিসেকেন্ড, ফাইলের আকার যাই হোক); কপি = কার্নেলের sendfile।
     * কিছু না মিললে বা ব্যর্থ হলে false (তখন আগের সাধারণ পথ)।
     */
    private suspend fun tryFastLocal(task: TransferEntity): Boolean = withContext(Dispatchers.IO) {
        if (task.sourceUri != null || task.mirror || task.profileId != null) return@withContext false
        val src = localPathOf(task.srcFs, task.srcPath) ?: return@withContext false
        val dst = localPathOf(task.dstFs, task.dstPath) ?: return@withContext false
        if (!src.exists() || dst.exists()) return@withContext false
        runCatching {
            dst.parentFile?.mkdirs()
            if (task.move) {
                java.nio.file.Files.move(src.toPath(), dst.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE)
                true
            } else if (src.isFile) {
                java.io.FileInputStream(src).channel.use { from ->
                    java.io.FileOutputStream(dst).channel.use { to ->
                        var pos = 0L
                        val size = from.size()
                        while (pos < size) {
                            ensureActive()
                            pos += from.transferTo(pos, minOf(size - pos, 64L * 1024 * 1024), to)
                        }
                    }
                }
                dst.setLastModified(src.lastModified())
                true
            } else false
        }.getOrElse { dst.takeIf { d -> !task.move && d.isFile }?.delete(); false }
    }

    private suspend fun runTask(task: TransferEntity): Outcome {
        names[task.id] = task.name
        active += task.id
        try {
            return runTaskInner(task)
        } finally {
            active -= task.id
            progress.remove(task.id); names.remove(task.id); stageText.remove(task.id)
        }
    }

    private suspend fun runTaskInner(task: TransferEntity): Outcome {
        val dao = repo.dao
        val api = repo.api
        val id = task.id
        val group = "dm-$id"
        var jobId: Long? = null
        var outcome = Outcome.FAILED
        var error: String? = null
        var apkEntry: SidecarEntry? = null
        var zipIdx: ByteArray? = null
        var zipSize = 0L
        // আপলোডের সঙ্গে পাশাপাশি চলা থাম্বনেইল ইত্যাদির কাজ (একক ফাইল / ফোল্ডার)
        var sideJob: Deferred<Side?>? = null
        var dirSideJob: Deferred<Unit>? = null
        var dirItems: MutableList<DirItem>? = null
        var handedOff = false
        // আপলোডের দুটি তারিখের একটি: তোলার/বানানোর তারিখ (ms) ও ফাইলের আকার; আপলোডের তারিখ শেষে 'এখন'
        var takenMs: Long? = null
        var upSize = -1L

        // ফোল্ডার (copy/sync): ভেতরের প্রতিটি ফাইল আলাদা কাজ হয়ে লাইনে ঢোকে — Upload files-এর মতোই Transfers ট্যাবে প্রতিটি ফাইল দেখা যায়
        // ও ক্লাউডের ফোল্ডারে ধূসর→রঙিন হয়
        if (expandDir(task)) {
            withContext(NonCancellable) { release(id, group); repo.emitFinished() }
            return Outcome.EXPANDED
        }
        // ক্লাউডে একই নাম ও একই আকারের ফাইল আগেই থাকলে কোনো কাজ (কপি, থাম্বনেইল, আপলোড) ছাড়াই বাদ
        reportStage(task, TransferStage.WORKING, true)
        if (alreadyUploaded(task)) return Outcome.SKIPPED

        val fast = tryFastLocal(task)
        if (fast) outcome = Outcome.DONE else try {
            dao.setStatus(id, TransferStatus.PREPARING, null, null)

            // শুধু দ্রুত প্রস্তুতি (অস্থায়ী কপি + তারিখ); থাম্বনেইল আপলোডের সঙ্গে পাশাপাশি হবে
            val prep = prepareCancellable(task)
            val srcFs = prep.srcFs
            val srcPath = prep.srcPath
            takenMs = prep.takenMs
            upSize = prep.upSize
            if (id in repo.cancelRequested) throw UserCancelled()

            val cloudUp = task.dstFs.endsWith(":") && !task.dstFs.startsWith("/") &&
                (task.sourceUri != null || srcFs.startsWith("/") || srcFs.endsWith(":/"))
            if (cloudUp) reportStage(task, TransferStage.UPLOAD, true) else repo.clearStage(id)
            val tuning = tuningFor(srcFs, task.dstFs, single = !task.isDir)
            // ফোল্ডার: থাম্বনেইল ইত্যাদি আপলোডের আগে নয়, আপলোডের সঙ্গে পাশাপাশি বানানো (আগে এটাই লাইন আটকে দিত)
            val dirRoot = if (task.isDir && cloudUp) localPathOf(srcFs, srcPath)?.takeIf { it.isDirectory } else null
            if (dirRoot != null && finalizers.size < MAX_SIDE_BACKLOG) {
                val items = java.util.Collections.synchronizedList(mutableListOf<DirItem>())
                dirItems = items
                dirSideJob = sideScope.async { dirSidecars(task, dirRoot, items, allowFast = !task.move) }
            }
            // একক ফাইল: "move" হলে সোর্স মুছে যাবে, তাই আগেই (সময়সীমায়) বানানো; নইলে আপলোডের পাশাপাশি
            val sideWanted = !task.isDir && cloudUp &&
                (sidecar.supports(task.name) || task.name.endsWith(".zip", ignoreCase = true))
            if (sideWanted) {
                if (task.move) {
                    buildSide(task, srcFs, srcPath)?.let { sd -> apkEntry = sd.entry; zipIdx = sd.zip; zipSize = sd.zipSize }
                } else if (finalizers.size < MAX_SIDE_BACKLOG) {
                    // LAZY: আপলোড শেষ হলে (handOffFile) শুরু; আপলোডের সময় CPU/ডিস্ক ভাগ হয় না
                    sideJob = sideScope.async(start = kotlinx.coroutines.CoroutineStart.LAZY) { buildSide(task, srcFs, srcPath) }
                }
            }
            val job = if (task.isDir) {
                api.startDirJob(fsJoin(srcFs, srcPath), fsJoin(task.dstFs, task.dstPath), task.move, group, task.mirror, tuning)
            } else {
                api.startFileJob(srcFs, srcPath, task.dstFs, task.dstPath, task.move, group, tuning)
            }
            jobId = job
            repo.runningJobs[id] = job
            dao.setStatus(id, TransferStatus.RUNNING, null, null)

            var lastWrite = 0L
            var stopSent = false
            // ফোল্ডার-কাজ: কোন ফাইল চলছে/শেষ — ফোল্ডার ব্রাউজে ধূসর→রঙিন দেখানোর জন্য
            val dirDone = HashSet<String>()
            var prevKeys: Set<String> = emptySet()
            var doneSnap: Set<String> = emptySet()
            while (true) {
                delay(500)
                // Cancel, job তৈরির ঠিক আগে/পরে চাপা হলেও যেন মিস না হয়
                if (!stopSent && id in repo.cancelRequested) { api.stopJob(job); stopSent = true }
                val status = api.jobStatus(job)
                val stats = api.groupStats(group)
                if (task.isDir) {
                    val cur = stats.transferring.associate { it.name to (it.bytes to it.size) }
                    val gone = prevKeys - cur.keys
                    if (gone.isNotEmpty()) { dirDone += gone; doneSnap = dirDone.toSet() }
                    prevKeys = cur.keys
                    repo.setDirProgress(id, TransferRepository.DirProgress(cur, doneSnap))
                }
                val now = SystemClock.elapsedRealtime()
                if (status.finished || now - lastWrite >= 1000) {
                    lastWrite = now
                    dao.updateProgress(id, stats.bytes, stats.totalBytes, stats.speed.toLong())
                    progress[id] = stats.bytes to stats.totalBytes
                    post(
                        task,
                        if (cloudUp) stageLabel(TransferStage.UPLOAD) + progressText(stats).let { if (it.isEmpty()) "" else " · $it" } else progressText(stats),
                        stats.bytes,
                        stats.totalBytes,
                    )
                }
                if (status.finished) {
                    if (status.success) {
                        // ফোল্ডার: যা প্রস্তুত হয়েছে তা পেছনে কমিট হবে; লাইন এখানে অপেক্ষা করে না
                        val dj = dirSideJob
                        val di = dirItems
                        if (dj != null && di != null) { handOffDir(task, dj, di); dirSideJob = null }
                        // যাচাই: ক্লাউডে ফাইলটি আছে ও আকার ঠিক আছে (rclone নিজেও আপলোডের পর আকার/হ্যাশ মেলায়)
                        if (!task.isDir && upSize >= 0 && task.dstFs.endsWith(":") && !task.dstFs.startsWith("/")) {
                            val remoteSize = runCatching { api.stat(task.dstFs, task.dstPath)?.size }.getOrNull()
                            if (remoteSize != upSize) throw IOException("$VERIFY_FAILED: expected $upSize, found $remoteSize")
                        }
                        outcome = Outcome.DONE
                    } else {
                        outcome = if (id in repo.cancelRequested) Outcome.CANCELLED else Outcome.FAILED
                        error = status.error.ifBlank { null }
                    }
                    break
                }
            }
        } catch (e: CancellationException) {
            // সিস্টেম কর্মীকে থামিয়ে দিয়েছে: কাজ থামিয়ে আবার লাইনে রাখা হয়
            withContext(NonCancellable) {
                sideJob?.cancel(); dirSideJob?.cancel()
                jobId?.let { api.stopJob(it) }
                if (id in repo.pauseRequested) {
                    dao.setStatus(id, TransferStatus.PAUSED, null, null)
                } else if (id in repo.cancelRequested) {
                    dao.setStatus(id, TransferStatus.CANCELLED, null, System.currentTimeMillis())
                } else {
                    dao.setStatus(id, TransferStatus.QUEUED, null, null)
                }
                release(id, group, keepStage = id !in repo.cancelRequested)
            }
            throw e
        } catch (e: UserCancelled) {
            outcome = Outcome.CANCELLED
        } catch (e: Exception) {
            outcome = if (id in repo.cancelRequested) Outcome.CANCELLED else Outcome.FAILED
            error = e.message ?: e.toString()
        }

        // ব্যর্থ/বাতিল হলে পাশাপাশি চলা প্রস্তুতি থামানো (সফল হলে ওপরে পেছনে কমিটে গেছে)
        if (outcome != Outcome.DONE) { sideJob?.cancel(); dirSideJob?.cancel() }
        if (error != null) errors[id] = error else errors.remove(id)
        withContext(NonCancellable) {
            val now = System.currentTimeMillis()
            when (outcome) {
                Outcome.DONE -> {
                    dao.setDone(id, now)
                    if (task.move && !task.mirror && task.sourceUri == null) runCatching { relocateMarks(task) }
                    if (!task.isDir) runCatching { recordRecent(task) }
                    runCatching { recordFolderSizes(task, if (!task.isDir && upSize >= 0) upSize else dao.getById(id)?.bytesTotal ?: 0L) }
                    apkEntry?.let { runCatching { sidecar.commit(task.dstFs, task.dstPath, it) } }
                    zipIdx?.let { b -> runCatching { (applicationContext as DriveMountApp).zipIndex.storeAndUpload(task.dstFs, task.dstPath, zipSize, b) } }
                    sideJob?.let { j -> handOffFile(task, j); handedOff = true; sideJob = null }
                    // দুটি তারিখ জমা: তোলার তারিখ আর আপলোডের তারিখ (এখন); শুধু ক্লাউডে আপলোড হলে, যেকোনো ধরনের ফাইলে
                    if (!task.isDir && upSize >= 0 && task.dstFs.endsWith(":") && !task.dstFs.startsWith("/")) {
                        runCatching {
                            fileDates.record(task.dstFs.removeSuffix(":"), task.dstFs, task.dstPath, upSize, takenMs ?: 0L, now)
                        }
                    }
                    if (task.openWhenDone) announceOpen(task)
                    // থাম্বনেইল/seek-sheet গ্যারান্টির জন্য নথিভুক্ত (শেষে যা বাকি থাকবে তা স্ট্রিম থেকে বানানো হবে)
                    if (!task.openWhenDone && isCloudDst(task)) runCatching {
                        if (!task.isDir) {
                            val sz = if (upSize >= 0) upSize else dao.getById(id)?.bytesTotal ?: -1L
                            if (sz >= 0) PrepRepair.record(applicationContext, task.dstFs, task.dstPath, sz)
                        } else {
                            recordDirUploads(task)
                        }
                    }
                }
                Outcome.FAILED -> {
                    com.drivemount.app.data.DiagLog.log("transfer", "failed id=$id ${task.name}: $error")
                    dao.setStatus(id, TransferStatus.FAILED, error ?: "Unknown error", now)
                }
                Outcome.CANCELLED ->
                    if (id in repo.pauseRequested) dao.setStatus(id, TransferStatus.PAUSED, null, null)
                    else dao.setStatus(id, TransferStatus.CANCELLED, null, now)
                Outcome.SKIPPED, Outcome.EXPANDED -> Unit
            }
            finishProfile(task, outcome, error, now)
            // নেট/যাচাই-ব্যর্থ হলে আবার চেষ্টা হবে: স্টেজ করা কপি রেখে দেওয়া, যাতে আবার কপি করতে না হয়
            release(id, group, keepStage = handedOff || (outcome == Outcome.FAILED && isRetryable(error)))
            repo.emitFinished()
        }
        return outcome
    }

    /** পেস্ট/কাটা (move) শেষ হলে Like, Dislike ও প্লেলিস্ট নতুন পথে সরানো, যাতে সরালে মার্ক না হারায় */
    private suspend fun relocateMarks(task: TransferEntity) {
        val app = applicationContext as DriveMountApp
        val accounts = app.database.accountDao().getAll()
        fun idOf(fs: String) = accounts.firstOrNull { com.drivemount.app.engine.fsRootFor(it.remoteName, it.backendType) == fs }?.id
        val src = idOf(task.srcFs) ?: return
        val dst = idOf(task.dstFs) ?: return
        app.mediaMarks.relocate(src, task.srcPath, dst, task.dstPath, task.isDir)
    }

    /** কাজ শেষের পরিষ্কার-পরিচ্ছন্নতা */
    private suspend fun release(id: Long, group: String, keepStage: Boolean = false) {
        repo.api.deleteStats(group)
        repo.clearStage(id)
        repo.clearDirProgress(id)
        repo.runningJobs.remove(id)
        repo.cancelRequested.remove(id)
        repo.pauseRequested.remove(id)
        if (!keepStage) File(applicationContext.cacheDir, "upload/$id").deleteRecursively()
    }

    /** সোর্স যদি ফোনের লোকাল ফাইল হয় তবে সেটি (আপলোডের অস্থায়ী কপি, ফোনের পথ, বা Local অ্যাকাউন্ট); নইলে null */
    /** গতির সেটিং: ক্লাউড-দিকের অ্যাকাউন্টের ধরন দেখে; বন্ধ থাকলে null (rclone-এর ডিফল্ট) */
    private suspend fun tuningFor(srcFs: String, dstFs: String, single: Boolean = false): org.json.JSONObject? {
        if (!TransferTuning.isFast(applicationContext)) return TransferTuning.baseConfig()
        val remote = listOf(srcFs, dstFs)
            .firstOrNull { !it.startsWith("/") && it.contains(':') && !it.endsWith(":/") }
            ?.substringBefore(':')
        val type = remote?.let { r ->
            runCatching {
                (applicationContext as DriveMountApp).database.accountDao().getAll().firstOrNull { it.remoteName == r }?.backendType
            }.getOrNull()
        }
        return TransferTuning.config(type, single)
    }

    /** ফোল্ডারের আকার: ক্লাউডে ওঠা জিনিসের আকার ওপরের সব ফোল্ডারে যোগ; "সরানো" হলে ক্লাউড-সোর্সের ফোল্ডার থেকে বিয়োগ */
    private fun recordFolderSizes(task: TransferEntity, bytes: Long) {
        if (bytes <= 0) return
        fun remoteOf(fs: String) = fs.takeIf { !it.startsWith("/") && it.contains(':') && !it.endsWith(":/") }?.substringBefore(':')
        val sizes = (applicationContext as DriveMountApp).folderSizes
        remoteOf(task.dstFs)?.let { sizes.added(it, task.dstPath, bytes, task.isDir) }
        if (task.move) remoteOf(task.srcFs)?.let { sizes.removed(it, task.srcPath, bytes, task.isDir) }
    }

    /** Home "Recent"-এর জন্য: ক্লাউডে ওঠা (UPLOADED) বা ক্লাউড থেকে নামা (DOWNLOADED) ফাইল */
    private suspend fun recordRecent(task: TransferEntity) {
        fun remoteOf(fs: String) = fs.takeIf { !it.startsWith("/") && it.contains(':') && !it.endsWith(":/") }?.substringBefore(':')
        val dao = (applicationContext as DriveMountApp).database.accountDao()
        val recent = (applicationContext as DriveMountApp).recent
        val dstRemote = remoteOf(task.dstFs)
        val srcRemote = remoteOf(task.srcFs)
        if (dstRemote != null) {
            val acc = dao.getAll().firstOrNull { it.remoteName == dstRemote } ?: return
            recent.record(com.drivemount.app.data.RecentStore.Kind.UPLOADED, acc.id, task.dstPath, task.name)
        } else if (srcRemote != null) {
            val acc = dao.getAll().firstOrNull { it.remoteName == srcRemote } ?: return
            recent.record(com.drivemount.app.data.RecentStore.Kind.DOWNLOADED, acc.id, task.srcPath, task.name)
        }
    }

    private fun localFileOf(fs: String, path: String): File? {
        val file = when {
            fs.startsWith("/") -> File(fs, path)
            fs.endsWith(":/") -> File("/$path")
            else -> return null
        }
        return file.takeIf { it.isFile }
    }

    private fun announceOpen(task: TransferEntity) {
        val file = File(task.dstFs, task.dstPath)
        if (!file.exists()) return
        val mime = guessMime(file.name)
        repo.emitOpen(OpenRequest(file.absolutePath, mime))
        TransferNotifications.openFile(applicationContext, file, mime)
    }

    /** বাছাই করা ফাইলের (content URI) অস্থায়ী কপি বানায়, কারণ rclone শুধু পথ থেকে পড়তে পারে */
    private suspend fun stageUpload(task: TransferEntity): File = withContext(Dispatchers.IO) {
        val dir = File(applicationContext.cacheDir, "upload/${task.id}").apply { mkdirs() }
        val safeName = task.name.replace('/', '_').ifBlank { "file" }
        val out = File(dir, safeName)
        // Process Kill-এর পরের চেষ্টা: আগে পুরো কপি হয়ে থাকলে (.part থেকে নাম বদল হয়েছিল) আবার কপি নয়
        val expected = runCatching {
            applicationContext.contentResolver.query(Uri.parse(task.sourceUri), arrayOf(android.provider.OpenableColumns.SIZE), null, null, null)
                ?.use { c -> if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null }
        }.getOrNull()
        if (out.isFile && out.length() > 0 && (expected == null || expected == out.length())) return@withContext out
        val part = File(dir, "$safeName.part")
        val input = applicationContext.contentResolver.openInputStream(Uri.parse(task.sourceUri))
            ?: throw IOException("Cannot read the selected file")
        input.use { source ->
            part.outputStream().use { sink ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    ensureActive()
                    if (task.id in repo.cancelRequested) throw UserCancelled()
                    val n = source.read(buffer)
                    if (n < 0) break
                    sink.write(buffer, 0, n)
                }
            }
        }
        if (expected != null && part.length() != expected) { part.delete(); throw IOException("Copy incomplete") }
        out.delete()
        if (!part.renameTo(out)) throw IOException("Could not finalize the staged copy")
        out
    }

    private fun progressText(stats: GroupStats): String =
        if (stats.totalBytes > 0) {
            "${formatBytes(stats.bytes)} / ${formatBytes(stats.totalBytes)}"
        } else {
            ""
        }

    /** পুরোনো অস্থায়ী ফাইল (খোলার জন্য নামানো, আপলোডের কপি) ২৪ ঘণ্টা পরে মুছে ফেলে */
    private fun cleanOldCache() {
        val limit = System.currentTimeMillis() - 24L * 60 * 60 * 1000
        listOf("open", "upload", "saf", "fast_tmp").forEach { name ->
            File(applicationContext.cacheDir, name).listFiles()?.forEach {
                if (it.lastModified() < limit) it.deleteRecursively()
            }
        }
    }
}
