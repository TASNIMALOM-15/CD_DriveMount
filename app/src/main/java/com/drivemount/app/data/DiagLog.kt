package com.drivemount.app.data

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** ছোট ডায়াগনস্টিক লগ (ফাইলে, ২০০ KB-এর বেশি হলে পুরোনো অর্ধেক ফেলে); Settings থেকে শেয়ার করা যায় */
object DiagLog {
    @Volatile private var file: File? = null
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)

    fun init(ctx: Context) { file = File(ctx.applicationContext.filesDir, "diag.log") }

    @Synchronized
    fun log(tag: String, msg: String) {
        val f = file ?: return
        runCatching {
            if (f.length() > 200_000L) {
                val keep = f.readText().takeLast(100_000)
                f.writeText(keep.substringAfter('\n'))
            }
            f.appendText("${fmt.format(Date())} [$tag] ${msg.take(300).replace('\n', ' ')}\n")
        }
    }

    @Synchronized
    fun read(maxChars: Int = 60_000): String = runCatching { file?.takeIf { it.isFile }?.readText()?.takeLast(maxChars) ?: "" }.getOrDefault("")

    @Synchronized
    fun clear() { runCatching { file?.delete() } }
}
