package com.drivemount.app.data.meta

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.drivemount.app.engine.RcloneApi
import com.drivemount.app.engine.joinPath
import com.drivemount.app.security.VaultCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * ছবির "মাঝারি" প্রিভিউ (~১২৮০px, ~১০০-২০০KB)।
 *  - আপলোডের সময় বানিয়ে ক্লাউডের `.dmmeta/prev/<id>.webp`-এ রাখা হয়
 *  - ফোনে এনক্রিপ্টেড ক্যাশে (আলাদা, বড় সীমার) জমে থাকে, তাই ইন্টারনেট ছাড়াও ছবি দেখা যায়
 *  - ফুল-স্ক্রিনে আসল ছবির আগে এটি দেখানো হয়
 * সব ভারী কাজ পেছনের থ্রেডে; UI শুধু একটি ছোট ছবি ডিকোড করে।
 */
class PhotoPreviews(
    private val context: Context,
    private val api: RcloneApi,
    private val cache: VaultCache,
) {
    private val prefs = context.getSharedPreferences("photos_ui", Context.MODE_PRIVATE)

    /** Photos ট্যাবের ফোল্ডারের প্রিভিউ আগেভাগে ফোনে জমানো (শুধু Wi-Fi-তে) */
    var offlineEnabled: Boolean
        get() = prefs.getBoolean("offline", true)
        set(v) { prefs.edit().putBoolean("offline", v).apply() }

    private val missing = ConcurrentHashMap.newKeySet<String>()

    private fun key(remote: String, path: String, size: Long) = "$remote|$path|$size"

    /** ছোট ছবির আলাদা প্রিভিউ লাগে না: আসল ছবিই যথেষ্ট ছোট */
    fun needsPreview(size: Long) = size >= MIN_ORIGINAL_BYTES

    fun has(remote: String, path: String, size: Long) = cache.has(NS, key(remote, path, size))

    fun store(remote: String, path: String, size: Long, bytes: ByteArray) {
        cache.put(NS, key(remote, path, size), bytes)
    }

    fun removeLocal(remote: String, path: String, size: Long) {
        cache.remove(NS, key(remote, path, size))
        missing.remove(key(remote, path, size))
    }

    fun usedBytes(): Long = cache.sizeBytes()

    fun clear() {
        cache.clear()
        missing.clear()
    }

    /** ক্লাউডে প্রিভিউয়ের পথ: নাম+সাইজ থেকে হ্যাশ, তাই ফাইল বদলালে পুরোনো প্রিভিউ আর মেলে না */
    fun remotePath(path: String, size: Long): String {
        val dir = path.substringBeforeLast('/', "")
        val name = path.substringAfterLast('/')
        val id = MessageDigest.getInstance("SHA-1").digest("$name|$size".toByteArray())
            .joinToString("") { "%02x".format(it) }.take(20)
        return joinPath(joinPath(joinPath(dir, META_DIR), "prev"), "$id.webp")
    }

    private val scaled = object : android.util.LruCache<String, Bitmap>(8 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    /** বড় গ্রিডের থাম্বনেল: মাঝারি প্রিভিউ ছোট করে ডিকোড (লোকাল ক্যাশ থেকেই, নেটওয়ার্ক নয়); না থাকলে null */
    suspend fun bitmapForGrid(remote: String, path: String, size: Long, maxSide: Int): Bitmap? = withContext(Dispatchers.IO) {
        val k = "${key(remote, path, size)}|$maxSide"
        scaled.get(k)?.let { return@withContext it }
        val bytes = cache.get(NS, key(remote, path, size)) ?: return@withContext null
        val b = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, b)
        var sample = 1
        while (maxOf(b.outWidth, b.outHeight) / (sample * 2) >= maxSide) sample *= 2
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: return@withContext null
        scaled.put(k, bmp)
        bmp
    }

    suspend fun bitmap(remote: String, path: String, size: Long): Bitmap? = withContext(Dispatchers.IO) {
        val bytes = cache.get(NS, key(remote, path, size)) ?: return@withContext null
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    }

    /** ক্লাউড থেকে প্রিভিউটি (ছোট ফাইল) এনে ফোনে রাখে; নেই/ব্যর্থ হলে false (এই সেশনে আর চেষ্টা নয়) */
    suspend fun fetchRemote(remote: String, fs: String, path: String, size: Long): Boolean {
        if (has(remote, path, size)) return true
        val k = key(remote, path, size)
        if (k in missing) return false
        val tmp = File(context.cacheDir, "prev_dl/${System.nanoTime()}").apply { mkdirs() }
        return try {
            val rp = remotePath(path, size)
            val bytes = bundles.read(fs, rp) ?: run {
                api.transferFile(fs, rp, tmp.absolutePath, "p.webp", false)
                File(tmp, "p.webp").readBytes()
            }
            if (bytes.isEmpty()) throw IllegalStateException("empty")
            store(remote, path, size, bytes)
            true
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            missing.add(k)
            false
        } finally {
            tmp.deleteRecursively()
        }
    }

    /**
     * ছোট ছবি (৩০০KB-র কম): আলাদা প্রিভিউ নেই, আসল ছবিটাই যথেষ্ট ছোট। সেটিই ফোনের এনক্রিপ্টেড ক্যাশে রাখা,
     * যাতে অফলাইনেও সবচেয়ে ছোট থাম্বনেল নয়, পুরো স্পষ্ট ছবি দেখা যায়।
     */
    suspend fun fetchSmallOriginal(remote: String, fs: String, path: String, size: Long): Boolean {
        if (size <= 0 || needsPreview(size)) return false
        if (has(remote, path, size)) return true
        val k = key(remote, path, size)
        if (k in missing) return false
        val tmp = File(context.cacheDir, "prev_dl/${System.nanoTime()}").apply { mkdirs() }
        return try {
            api.transferFile(fs, path, tmp.absolutePath, "o.bin", false)
            val bytes = File(tmp, "o.bin").readBytes()
            if (bytes.isEmpty()) throw IllegalStateException("empty")
            store(remote, path, size, bytes)
            true
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            missing.add(k)
            false
        } finally {
            tmp.deleteRecursively()
        }
    }

    /** ফোল্ডারের সাইডকার তালিকায় প্রিভিউটি আছে জানা থাকলেই শুধু আনে (ব্যর্থ রিকোয়েস্ট বাঁচাতে) */
    suspend fun ensureCached(remote: String, fs: String, path: String, size: Long, existing: Set<String>): Boolean {
        if (!needsPreview(size)) return true
        if (has(remote, path, size)) return true
        if (remotePath(path, size) !in existing && !bundles.has(fs, remotePath(path, size))) return false
        return fetchRemote(remote, fs, path, size)
    }

    /** ফাইল কপি/সরানো/নাম বদলে: প্রিভিউ নতুন পথের জন্য ফোনে বসানো ও ক্লাউডে (নতুন নামের হ্যাশে) তোলা */
    suspend fun migrate(srcRemote: String, dstRemote: String, dstFs: String, oldPath: String, newPath: String, size: Long) {
        var bytes = withContext(Dispatchers.IO) { cache.get(NS, key(srcRemote, oldPath, size)) }
        if (bytes == null && srcRemote == dstRemote && fetchRemote(srcRemote, dstFs, oldPath, size)) {
            bytes = withContext(Dispatchers.IO) { cache.get(NS, key(srcRemote, oldPath, size)) } // ফোনের ক্যাশে না থাকলে উৎস থেকে এনে
        }
        if (bytes == null) return
        store(dstRemote, newPath, size, bytes)
        enqueueUpload(dstFs, newPath, size, bytes)
    }

    // ---------------- আপলোড ----------------

    private val queue = SidecarUploadQueue(context, api, "prev_up") // আগের (আলাদা-ফাইল) লাইন: বাকিগুলো শেষ করার জন্য
    private val bundles get() = BundleHub.of(context, api)

    /** উৎস-ফোল্ডারের (key) ক্লাউডে থাকা প্রিভিউ-ফাইলের পথ: তালিকা থেকে জানা, ব্যাকগ্রাউন্ড কাজ এটি ব্যবহার করে */
    val remoteSets = java.util.concurrent.ConcurrentHashMap<String, Set<String>>()

    fun enqueueUpload(fs: String, path: String, size: Long, bytes: ByteArray) =
        bundles.stage(fs, remotePath(path, size), bytes)

    /** জমে থাকা প্রিভিউগুলো ক্লাউডে পাঠায় (কাজের লাইন ফাঁকা হলে); ব্যর্থ হলে ফোনের কপি থেকেই যায় */
    suspend fun flushUploads() = queue.flush()
    fun uploadStats(): Pair<Int, Int> = queue.waiting() to queue.failed()
    fun resetFailedUploads() = queue.resetFailed()

    private companion object {
        const val NS = "prev"
        const val MIN_ORIGINAL_BYTES = 300L * 1024
    }
}
