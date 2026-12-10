package com.drivemount.app.ui.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.drivemount.app.R
import com.drivemount.app.engine.TransferTuning
import com.drivemount.app.ui.components.DmCard

/** দ্রুত (multi-thread) ট্রান্সফারের সুইচ + একসঙ্গে কয়টি ফাইল আপলোড হবে */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TransferSpeedCard() {
    val context = LocalContext.current
    var fast by remember { mutableStateOf(TransferTuning.isFast(context)) }
    var parallel by remember { mutableStateOf(TransferTuning.parallelFiles(context)) }
    DmCard {
      Column {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.weight(1f)) {
                Text(stringResource(R.string.transfer_fast_title), style = MaterialTheme.typography.titleMedium)
                Text(
                    stringResource(R.string.transfer_fast_desc),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(checked = fast, onCheckedChange = { fast = it; TransferTuning.setFast(context, it) })
        }
        Spacer(Modifier.height(12.dp))
        Text(stringResource(R.string.transfer_parallel_title), style = MaterialTheme.typography.titleMedium)
        Text(
            stringResource(R.string.transfer_parallel_desc),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (n in listOf(1, 2, 4, 6, 8)) {
                FilterChip(
                    selected = parallel == n,
                    onClick = { parallel = n; TransferTuning.setParallelFiles(context, n) },
                    label = { Text(n.toString()) },
                )
            }
        }
      }
    }
}
