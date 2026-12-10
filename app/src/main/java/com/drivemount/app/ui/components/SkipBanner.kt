package com.drivemount.app.ui.components

import android.graphics.Bitmap
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.clickable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.SkipForward as LuSkipForward
import com.drivemount.app.DriveMountApp
import com.drivemount.app.R
import com.drivemount.app.engine.guessMime
import com.drivemount.app.ui.browser.LocalThumbs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * "Auto Skip · Already uploaded" ব্যানার: ক্লাউডে একই নাম ও আকারের ফাইল আগেই থাকায় যে ফাইল বাদ পড়েছে তার থাম্বনেইল + নাম + আকার,
 * আর পাশে ছোট "Upload anyway" বাটন। স্ক্রিনের ওপরে ভাসে, ৭ সেকেন্ড পরে নিজে সরে যায় (Transfers ট্যাবে সারিটি থাকে)।
 * একসঙ্গে অনেক ফাইল skip হলে সর্বশেষটি দেখায় আর "+N more skipped" লেখে।
 */
@Composable
fun SkipBannerHost(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val repo = (context.applicationContext as DriveMountApp).transferRepository
    val skips by repo.skips.collectAsState()
    var dismissedAt by remember { mutableLongStateOf(0L) }
    val scope = rememberCoroutineScope()
    val fresh = skips.filter { it.at > dismissedAt }
    val latest = fresh.lastOrNull()

    LaunchedEffect(latest?.taskId, fresh.size) {
        if (latest != null) {
            delay(7_000)
            dismissedAt = latest.at
        }
    }

    Box(modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 12.dp, vertical = 8.dp)) {
        AnimatedVisibility(
            visible = latest != null,
            enter = slideInVertically { -it } + fadeIn(),
            exit = slideOutVertically { -it } + fadeOut(),
        ) {
            // exit-এর সময়ও শেষ মানটি দেখানোর জন্য remember
            val shown = remember(latest) { latest }
            if (shown != null) {
                val isVideo = guessMime(shown.name).startsWith("video/")
                val isImage = guessMime(shown.name).startsWith("image/")
                val thumb by produceState<Bitmap?>(null, shown.taskId) {
                    value = if (isVideo || isImage) {
                        withContext(Dispatchers.IO) { LocalThumbs.load(context, shown.thumbUri, shown.thumbPath, isVideo, 120) }
                    } else null
                }
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    tonalElevation = 6.dp,
                    shadowElevation = 8.dp,
                    modifier = Modifier.fillMaxWidth().clickable { dismissedAt = shown.at },
                ) {
                    Row(
                        Modifier.padding(start = 10.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Box(
                            Modifier.size(46.dp).clip(RoundedCornerShape(10.dp)),
                            contentAlignment = Alignment.Center,
                        ) {
                            val t = thumb
                            if (t != null) {
                                Image(t.asImageBitmap(), null, contentScale = ContentScale.Crop, modifier = Modifier.size(46.dp))
                            } else {
                                androidx.compose.material3.Icon(
                                    Lucide.LuSkipForward, null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        Column(Modifier.weight(1f)) {
                            Text(
                                stringResource(R.string.skip_title) + " · " + stringResource(R.string.skip_subtitle),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                                maxLines = 1,
                            )
                            Text(
                                shown.name,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val more = (fresh.size - 1).coerceAtLeast(0)
                            Text(
                                formatBytes(shown.size) + if (more > 0) " · " + stringResource(R.string.skip_banner_more, more) else "",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                            )
                        }
                        TextButton(onClick = {
                            scope.launch { repo.uploadAnyway(shown.taskId) }
                            dismissedAt = shown.at
                        }) {
                            Text(stringResource(R.string.tr_upload_anyway), style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
        }
    }
}
