package com.drivemount.app.ui.browser

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.drivemount.app.R
import com.drivemount.app.engine.RemoteEntry
import kotlinx.coroutines.delay

/** "N items have no preview yet [Fix]": শুধু ওই ফাইলগুলোর প্রিভিউ বানায়; কাজ চলার সময় বাকি সংখ্যা দেখায় */
@Composable
fun PreviewFixBanner(vm: BrowserViewModel, entries: List<RemoteEntry>) {
    val missing by vm.missingPreviews.collectAsState()
    var fixing by remember { mutableStateOf(false) }
    LaunchedEffect(entries, fixing) {
        vm.refreshMissingPreviews()
        while (fixing) {
            delay(15_000)
            vm.refreshMissingPreviews()
        }
    }
    LaunchedEffect(missing.isEmpty()) { if (missing.isEmpty()) fixing = false }
    if (missing.isEmpty()) return
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.secondaryContainer)
            .padding(start = 16.dp, end = 8.dp, top = 2.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = if (fixing) stringResource(R.string.fix_banner_working, missing.size) else stringResource(R.string.fix_banner_text, missing.size),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSecondaryContainer,
            modifier = Modifier.weight(1f),
        )
        if (!fixing) {
            TextButton(onClick = { fixing = true; vm.fixMissingPreviews() }) { Text(stringResource(R.string.fix_banner_button)) }
        }
    }
}

/** বাছাই করা ফাইল/ফোল্ডারের কোন কোন ধরনের ক্যাশ মুছবে তা বেছে নেওয়ার ডায়ালগ */
@Composable
fun ClearCachedPreviewsDialog(onDismiss: () -> Unit, onConfirm: (Set<String>) -> Unit) {
    val kinds = listOf(
        "thumb" to R.string.ck_thumb, "preview" to R.string.ck_preview, "seek" to R.string.ck_seek,
        "vinfo" to R.string.ck_vinfo, "audio" to R.string.ck_audio, "apk" to R.string.ck_apk,
    )
    var chosen by remember { mutableStateOf(kinds.map { it.first }.toSet()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.cache_clear_selected)) },
        text = {
            Column {
                Text(stringResource(R.string.cache_clear_msg), style = MaterialTheme.typography.bodySmall)
                kinds.forEach { (k, res) ->
                    Row(
                        Modifier.fillMaxWidth().clickable { chosen = if (k in chosen) chosen - k else chosen + k },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = k in chosen, onCheckedChange = { chosen = if (it) chosen + k else chosen - k })
                        Text(stringResource(res))
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { onConfirm(chosen) }, enabled = chosen.isNotEmpty()) { Text(stringResource(R.string.cache_clear)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}
