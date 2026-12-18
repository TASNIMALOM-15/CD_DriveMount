package com.drivemount.app.data.meta

import android.content.Context
import com.drivemount.app.engine.RcloneApi
import com.drivemount.app.engine.joinPath
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/** সবখানে একটাই [Bundles] (প্রিভিউ, seek-sheet, ভিডিও-মেটা একই লাইন ভাগ করে) */
object BundleHub {
    @Volatile private var inst: Bundles? = null
    fun of(context: Context, api: RcloneApi): Bundles =
        inst ?: synchronized(this) { inst ?: Bundles(context.applicationContext, api).also { inst = it } }
}

/**
 * প্রিভিউ-শার্ড: প্রতিটি ফাইলের আলাদা প্রিভিউ/seek-sheet/মেটা আপলোড না করে, একই ফোল্ডারের অনেকগুলো (সর্বোচ্চ [MAX_ITEMS]টি বা [MAX_BYTES])
 * একটি `.dmmeta/bundle/<সময়>_<র‍্যান্ডম>.dmb` ফাইলে যায়। শার্ড একবার লেখা হলে আর বদলায় না (নতুন আপলোডে নতুন শার্ড)।
 *
 * ফরম্যাট: "DMB1" | indexLen(int) | count(int) | সূচি: [keyLen u8 | key "sub/id" | offset int | len int]* | তথ্য...
 * পড়া: শুধু সূচিসহ শুরুর অংশ + নির্দিষ্ট ফাইলের Range, তাই পুরো শার্ড নামে না (লোডিং ধীর হয় না)।
 * আগের আলাদা-ফাইল আপলোডগুলো আগের মতোই পড়া যায় (পাঠকেরা আগে শার্ড দেখে, না পেলে পুরোনো ফাইল)।
 */
class Bundles(private val context: Context, private val api: RcloneApi) {
    private class Staged(val fs: String, val remotePath: String, val file: File, val meta: File)
    private class Entry(val off: Int, val len: Int)
    private class Shard(val name: String, val index: Map<String, Entry>)
    private class Cached(val at: Long, val shards: List<Shard>)

    private val staged = ConcurrentHashMap<String, Staged>()
    @Volatile private var restored = false
    private val cacheMap = ConcurrentHashMap<String, Cached>()
    private val locks = ConcurrentHashMap<String, Mutex>()

    private val stageDir get() = File(context.filesDir, "sidecar_up/bundle_stage")
    private val idxDir get() = File(context.filesDir, "bundle_idx")

    // ---------------- আপলোড (লাইন) ----------------

    private fun idOf(fs: String, remotePath: String) =
        MessageDigest.getInstance("SHA-1").digest("$fs|$remotePath".toByteArray()).joinToString("") { "%02x".format(it) }.take(24)

    /** ডিস্কে জমা (অ্যাপ মরলেও থাকে); একই ফাইলের নতুন প্রিভিউ পুরোনোটি বদলে দেয় */
    fun stage(fs: String, remotePath: String, bytes: ByteArray) {
        runCatching {
            restore()
            stageDir.mkdirs()
            val id = idOf(fs, remotePath)
            val tmp = File(stageDir, "$id.tmp")
            tmp.writeBytes(bytes)
            val bin = File(stageDir, "$id.bin")
            val meta = File(stageDir, "$id.meta")
            meta.writeText("$fs\n$remotePath") // আগে মেটা, তারপর বাইট: মাঝপথে থামলে এতিম .bin থাকে না
            tmp.renameTo(bin)
            staged[id] = Staged(fs, remotePath, bin, meta)
        }
    }

    fun waiting(): Int { restore(); return staged.size }

    private fun restore() {
        if (restored) return
        restored = true
        stageDir.listFiles()?.forEach { f ->
            if (f.extension == "tmp") { f.delete(); return@forEach }
            if (f.extension != "meta") return@forEach
            val id = f.nameWithoutExtension
            val bin = File(stageDir, "$id.bin")
            val lines = runCatching { f.readText().split('\n') }.getOrNull()
            if (!bin.isFile || lines == null || lines.size < 2) { bin.delete(); f.delete(); return@forEach }
            staged.putIfAbsent(id, Staged(lines[0], lines[1], bin, f))
        }
    }

    private fun dirOf(remotePath: String): String? {
        val i = remotePath.indexOf("/$META_DIR/")
        return when {
            i >= 0 -> remotePath.substring(0, i)
            remotePath.startsWith("$META_DIR/") -> ""
            else -> null
        }
    }

    /** "…/.dmmeta/vseek/ab12.dms" → "vseek/ab12" */
    private fun keyOf(remotePath: String): String? {
        val parts = remotePath.split('/')
        if (parts.size < 2) return null
        val sub = parts[parts.size - 2]
        val id = parts.last().substringBeforeLast('.')
        return "$sub/$id"
    }

    suspend fun flush() = withContext(Dispatchers.IO) {
        restore()
        var stalls = 0
        val groups = staged.values.groupBy { it.fs to dirOf(it.remotePath) }
        for ((g, list) in groups) {
            val dir = g.second ?: continue
            val fs = g.first
            val sorted = list.sortedBy { it.file.lastModified() }
            var i = 0
            while (i < sorted.size) {
                if (SidecarGate.uploadsActive || stalls >= 2) return@withContext
                val chunk = ArrayList<Staged>()
                var bytes = 0L
                while (i < sorted.size && chunk.size < MAX_ITEMS && (chunk.isEmpty() || bytes < MAX_BYTES)) {
                    val s = sorted[i++]
                    if (!s.file.isFile) { s.meta.delete(); staged.values.remove(s); continue }
                    chunk += s; bytes += s.file.length()
                }
                if (chunk.isEmpty()) continue
                val ok = runCatching { uploadChunk(fs, dir, chunk) }.getOrElse {
                    if (it is kotlinx.coroutines.CancellationException) throw it
                    false
                }
                if (ok) {
                    chunk.forEach { s -> s.file.delete(); s.meta.delete(); staged.values.remove(s) }
                    cacheMap.remove("$fs|$dir")
                } else {
                    stalls++
                    com.drivemount.app.data.DiagLog.log("bundle", "shard upload stalled/failed dir=$dir items=${chunk.size}")
                }
            }
        }
    }

    private suspend fun uploadChunk(fs: String, dir: String, chunk: List<Staged>): Boolean {
        val items = chunk.mapNotNull { s -> keyOf(s.remotePath)?.let { it to s.file } }
        if (items.isEmpty()) return true
        val keys = items.map { it.first.toByteArray(Charsets.UTF_8) }
        val idxLen = keys.sumOf { 1 + it.size + 8 }
        var off = 12 + idxLen
        val hdr = ByteBuffer.allocate(12 + idxLen)
        hdr.put("DMB1".toByteArray(Charsets.US_ASCII)); hdr.putInt(idxLen); hdr.putInt(items.size)
        items.forEachIndexed { n, (_, f) ->
            hdr.put(keys[n].size.toByte()); hdr.put(keys[n])
            hdr.putInt(off); hdr.putInt(f.length().toInt())
            off += f.length().toInt()
        }
        val name = "%012x_%04x.dmb".format(System.currentTimeMillis(), (Math.random() * 65535).toInt())
        val tmpDir = File(context.cacheDir, "bundle_tmp").apply { mkdirs() }
        val out = File(tmpDir, name)
        try {
            out.outputStream().use { o -> o.write(hdr.array()); items.forEach { (_, f) -> f.inputStream().use { it.copyTo(o) } } }
            return api.copySmallBounded(tmpDir.absolutePath, name, fs, joinPath(joinPath(joinPath(dir, META_DIR), BUNDLE_SUB), name))
        } finally {
            out.delete()
        }
    }

    // ---------------- পড়া ----------------

    /** ক্লাউডের শার্ডে থাকলে সেই ফাইলের বাইট (শুধু ওই অংশের Range); নেই/ব্যর্থ হলে null */
    suspend fun read(fs: String, remotePath: String): ByteArray? = withContext(Dispatchers.IO) {
        val dir = dirOf(remotePath) ?: return@withContext null
        val key = keyOf(remotePath) ?: return@withContext null
        for (s in shardsOf(fs, dir)) {
            val e = s.index[key] ?: continue
            return@withContext runCatching {
                rangeRead(fs, joinPath(joinPath(joinPath(dir, META_DIR), BUNDLE_SUB), s.name), e.off.toLong(), e.len)
            }.getOrNull()?.takeIf { it.size == e.len }
        }
        null
    }

    suspend fun has(fs: String, remotePath: String): Boolean = withContext(Dispatchers.IO) {
        val dir = dirOf(remotePath) ?: return@withContext false
        val key = keyOf(remotePath) ?: return@withContext false
        shardsOf(fs, dir).any { key in it.index }
    }

    /** ফোল্ডারের শার্ডগুলো (নতুন আগে); ৫ মিনিট মনে রাখে, সূচি ডিস্কে স্থায়ী (শার্ড বদলায় না) */
    private suspend fun shardsOf(fs: String, dir: String): List<Shard> {
        val ck = "$fs|$dir"
        val now = System.currentTimeMillis()
        cacheMap[ck]?.let { if (now - it.at < TTL_MS) return it.shards }
        val lock = locks.getOrPut(ck) { Mutex() }
        return lock.withLock {
            cacheMap[ck]?.let { if (System.currentTimeMillis() - it.at < TTL_MS) return@withLock it.shards }
            val names = runCatching { api.list(fs, joinPath(joinPath(dir, META_DIR), BUNDLE_SUB)) }
                .getOrNull()?.filter { !it.isDir && it.name.endsWith(".dmb") }?.map { it.name }?.sortedDescending() ?: emptyList()
            val shards = ArrayList<Shard>()
            for (n in names) {
                val idx = runCatching { indexOf(fs, dir, n) }.getOrNull() ?: continue
                shards += Shard(n, idx)
            }
            cacheMap[ck] = Cached(System.currentTimeMillis(), shards)
            shards
        }
    }

    private suspend fun indexOf(fs: String, dir: String, name: String): Map<String, Entry>? {
        val f = File(idxDir, MessageDigest.getInstance("SHA-1").digest("$fs|$dir|$name".toByteArray()).joinToString("") { "%02x".format(it) } + ".idx")
        val cached = runCatching { if (f.isFile) parseIndex(f.readBytes()) else null }.getOrNull()
        if (cached != null) return cached
        val remote = joinPath(joinPath(joinPath(dir, META_DIR), BUNDLE_SUB), name)
        var head = rangeRead(fs, remote, 0L, 4096)
        if (head.size < 12) return null
        val need = 12 + ByteBuffer.wrap(head, 4, 4).int
        if (need > head.size) head = rangeRead(fs, remote, 0L, need)
        val bytes = head.copyOf(minOf(need, head.size))
        val idx = parseIndex(bytes) ?: return null
        runCatching { idxDir.mkdirs(); f.writeBytes(bytes) }
        return idx
    }

    private fun parseIndex(b: ByteArray): Map<String, Entry>? = runCatching {
        if (b.size < 12 || String(b, 0, 4, Charsets.US_ASCII) != "DMB1") return null
        val bb = ByteBuffer.wrap(b)
        bb.position(4)
        val idxLen = bb.int
        val count = bb.int
        if (b.size < 12 + idxLen) return null
        val m = HashMap<String, Entry>(count * 2)
        repeat(count) {
            val kl = bb.get().toInt() and 0xff
            val kb = ByteArray(kl); bb.get(kb)
            m[String(kb, Charsets.UTF_8)] = Entry(bb.int, bb.int)
        }
        m
    }.getOrNull()

    /** স্ট্রিম-সার্ভারের URL থেকে HTTP Range; সার্ভার Range না মানলে (200) প্রয়োজনীয় অংশ কেটে নেয় */
    private suspend fun rangeRead(fs: String, remote: String, off: Long, len: Int): ByteArray {
        val url = api.streamUrl(fs, remote, "application/octet-stream", background = true)
        return withContext(Dispatchers.IO) {
            val c = URL(url).openConnection() as HttpURLConnection
            try {
                c.connectTimeout = 8_000
                c.readTimeout = 30_000
                c.setRequestProperty("Range", "bytes=$off-${off + len - 1}")
                val code = c.responseCode
                if (code !in 200..299) throw java.io.IOException("http $code")
                c.inputStream.use { ins ->
                    if (code == 200 && off > 0) { var left = off; while (left > 0) { val s = ins.skip(left); if (s <= 0) break; left -= s } }
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(32 * 1024)
                    var total = 0
                    while (total < len) {
                        val n = ins.read(buf, 0, minOf(buf.size, len - total))
                        if (n < 0) break
                        out.write(buf, 0, n); total += n
                    }
                    out.toByteArray()
                }
            } finally {
                c.disconnect()
            }
        }
    }

    companion object {
        const val BUNDLE_SUB = "bundle"
        const val MAX_ITEMS = 50
        const val MAX_BYTES = 8L * 1024 * 1024
        private const val TTL_MS = 5L * 60 * 1000
    }
}
