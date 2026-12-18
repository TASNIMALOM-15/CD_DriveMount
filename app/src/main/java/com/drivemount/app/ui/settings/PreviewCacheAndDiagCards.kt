package com.drivemount.app.ui.settings

import android.content.Intent
import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.drivemount.app.DriveMountApp
import com.drivemount.app.R
import com.drivemount.app.data.DiagLog
import com.drivemount.app.ui.components.DmCard
import com.drivemount.app.ui.components.formatBytes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** ফোনে জমা ক্যাশের ধরন অনুযায়ী আকার + আলাদা Clear (ক্লাউডের প্রিভিউ ও আপলোড-অপেক্ষমাণ অক্ষত থাকে) */
@Composable
fun PreviewCacheCard() {
    val context = LocalContext.current
    val sidecar = (context.applicationContext as DriveMountApp).sidecar
    val scope = rememberCoroutineScope()
    val kinds = listOf(
        "thumb" to R.string.ck_thumb, "preview" to R.string.ck_preview, "seek" to R.string.ck_seek,
        "vinfo" to R.string.ck_vinfo, "audio" to R.string.ck_audio, "apk" to R.string.ck_apk,
    )
    var sizes by remember { mutableStateOf<Map<String, Long>>(emptyMap()) }
    var confirm by remember { mutableStateOf<String?>(null) }
    suspend fun refresh() { sizes = withContext(Dispatchers.IO) { kinds.associate { it.first to sidecar.cacheBytes(it.first) } } }
    LaunchedEffect(Unit) { refresh() }
    DmCard {
        Column {
            Text(stringResource(R.string.cache_title), style = MaterialTheme.typography.titleMedium)
            Text(
                stringResource(R.string.cache_desc),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            kinds.forEach { (k, res) ->
                val sz = sizes[k]
                Row(
                    Modifier.fillMaxWidth().padding(top = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(res), style = MaterialTheme.typography.bodyMedium)
                        Text(
                            if (sz != null) formatBytes(sz) else "…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    OutlinedButton(onClick = { confirm = k }, enabled = (sz ?: 0L) > 0) { Text(stringResource(R.string.cache_clear)) }
                }
            }
        }
    }
    confirm?.let { k ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(stringResource(R.string.cache_clear_title)) },
            text = { Text(stringResource(R.string.cache_clear_msg)) },
            confirmButton = {
                TextButton(onClick = {
                    confirm = null
                    scope.launch {
                        withContext(Dispatchers.IO) { sidecar.clearCache(k) }
                        refresh()
                    }
                }) { Text(stringResource(R.string.cache_clear)) }
            },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

/** ছোট লগ শেয়ার (সমস্যা হলে আমাকে/ডেভেলপারকে পাঠানোর জন্য) */
@Composable
fun DiagnosticsCard() {
    val context = LocalContext.current
    val app = context.applicationContext as DriveMountApp
    val scope = rememberCoroutineScope()
    DmCard {
        Column {
            Text(stringResource(R.string.diag_title), style = MaterialTheme.typography.titleMedium)
            Text(
                stringResource(R.string.diag_desc),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val build = runCatching {
                val pi = context.packageManager.getPackageInfo(context.packageName, 0)
                "${pi.versionName} (build ${androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(pi)})"
            }.getOrDefault("?")
            Text(
                stringResource(R.string.diag_build, build),
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(top = 4.dp),
            )
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { scope.launch {
                    val ver = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull() ?: "?"
                    val b = runCatching { app.sidecar.backlog() }.getOrNull()
                    val text = buildString {
                        appendLine("DriveMount diagnostics")
                        appendLine("App: $ver, build ${runCatching { androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(context.packageManager.getPackageInfo(context.packageName, 0)) }.getOrDefault(-1L)}")
                        appendLine("Android: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
                        appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
                        if (b != null) appendLine("Previews waiting: ${b.waiting}, failed: ${b.failed}")
                        appendLine("---")
                        append(DiagLog.read().ifBlank { "(log is empty)" })
                    }
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_SUBJECT, "DriveMount diagnostic log")
                        putExtra(Intent.EXTRA_TEXT, text)
                    }
                    context.startActivity(Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } }) { Text(stringResource(R.string.diag_share)) }
                TextButton(onClick = { DiagLog.clear() }) { Text(stringResource(R.string.diag_clear)) }
            }
        }
    }
}
