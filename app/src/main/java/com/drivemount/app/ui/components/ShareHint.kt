package com.drivemount.app.ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.drivemount.app.DriveMountApp
import com.drivemount.app.R

/** Share করা ফাইল অপেক্ষায় থাকলে (ব্রাউজারের বাইরে) নিচে ছোট নির্দেশনা + বাতিল */
@Composable
fun ShareHint(app: DriveMountApp, modifier: Modifier = Modifier) {
    val share by app.pendingShare.collectAsState()
    val inBrowser by app.inBrowser.collectAsState()
    if (share.isEmpty() || inBrowser) return
    Surface(
        modifier = modifier.navigationBarsPadding().padding(start = 16.dp, end = 16.dp, bottom = 96.dp),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.primaryContainer,
        shadowElevation = 6.dp,
    ) {
        Row(Modifier.padding(start = 16.dp, top = 4.dp, bottom = 4.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.share_hint, share.size), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f, fill = false))
            TextButton(onClick = { app.pendingShare.value = emptyList() }) { Text(stringResource(R.string.cancel)) }
        }
    }
}
