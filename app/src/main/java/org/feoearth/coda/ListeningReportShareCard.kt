// SPDX-License-Identifier: AGPL-3.0-or-later
package org.feoearth.coda

import android.Manifest
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import coil3.imageLoader
import coil3.request.ImageRequest
import coil3.request.allowHardware
import coil3.toBitmap
import java.io.File
import java.io.OutputStream
import kotlinx.coroutines.*

@Composable
internal fun ListeningReportShareCard(
    report: ListeningReport, label: String, artwork: ReportArtwork, dismiss: () -> Unit,
) {
    val context = LocalContext.current
    val title = stringResource(R.string.report_card_share)
    val description = stringResource(R.string.report_card_description, label)
    var retry by remember { mutableIntStateOf(0) }
    val preview by produceState<Result<Bitmap>?>(null, report, label, artwork, retry) {
        value = null
        value = runRequest {
            withContext(Dispatchers.Default) {
                val images = loadReportImages(context, report, artwork.cover)
                val palette = if (artwork.cover != null) artwork.palette else
                    ReportGradient.from(images[report.songs.firstOrNull()?.item?.artwork])
                renderReportCard(context, report, label, palette, images)
            }
        }
    }
    SettingsSheet(settingsBackground(false), atRoot = true, dismiss = dismiss, title = title) {
        Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
            CenteredActionToolbar(title, Modifier.fillMaxWidth().padding(horizontal = 8.dp), start = {}, end = {
                TextButton(onClick = dismiss) {
                    Text(stringResource(R.string.report_card_done), fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                }
            })
            val image = preview?.getOrNull()
            Column(
                Modifier.fillMaxSize().padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    val frame = Modifier.widthIn(max = 340.dp).aspectRatio(9f / 16f)
                        .shadow(if (image == null) 0.dp else 20.dp, RoundedCornerShape(24.dp), clip = true)
                    if (image != null) {
                        Image(remember(image) { image.asImageBitmap() }, description, frame)
                    } else {
                        Box(frame.background(MaterialTheme.colorScheme.onSurface.copy(alpha = .06f)),
                            contentAlignment = Alignment.Center) {
                            if (preview == null) CircularProgressIndicator()
                            else TextButton(onClick = { retry++ }) { Text(stringResource(R.string.report_card_retry)) }
                        }
                    }
                }
                if (image != null) ReportCardActions(image, description)
            }
        }
    }
}

@Composable
private fun ReportCardActions(image: Bitmap, description: String) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val toast = rememberCodaToast()
    var busy by remember { mutableStateOf(false) }
    val saveFailed = stringResource(R.string.report_card_save_failed)
    val shareFailed = stringResource(R.string.report_card_share_failed)
    val saved = stringResource(R.string.report_card_saved)
    val denied = stringResource(R.string.report_card_storage_denied)
    fun save() {
        busy = true
        scope.launch {
            val result = runRequest {
                withContext(Dispatchers.IO) { saveReportToAlbum(context.contentResolver, image) }
            }
            busy = false
            toast(if (result.isSuccess) saved else saveFailed)
        }
    }
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) save() else {
            busy = false
            toast(denied)
        }
    }
    Row(Modifier.widthIn(max = 340.dp).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        ReportAction(stringResource(R.string.report_card_send), PlayerIcons.Share, !busy, primary = true) {
            scope.launch {
                busy = true
                runRequest {
                    val send = withContext(Dispatchers.IO) { reportShareIntent(context, image) }
                    send.putExtra(Intent.EXTRA_TITLE, description)
                    context.startActivity(Intent.createChooser(send, description))
                }.onFailure { toast(shareFailed) }
                busy = false
            }
        }
        ReportAction(stringResource(R.string.report_card_save), ImageVector.vectorResource(R.drawable.report_card_save),
            !busy, primary = false) {
            if (Build.VERSION.SDK_INT >= 29) save() else {
                busy = true
                runRequest { request.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE) }.onFailure {
                    busy = false
                    toast(saveFailed)
                }
            }
        }
    }
}

@Composable
private fun RowScope.ReportAction(
    label: String, icon: ImageVector, enabled: Boolean, primary: Boolean, onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) .96f else 1f,
        if (LocalReducedMotion.current) snap() else CodaMotion.press, label = "Report action")
    val ink = MaterialTheme.colorScheme.onSurface
    Button(onClick, Modifier.weight(1f).heightIn(min = 50.dp).graphicsLayer { scaleX = scale; scaleY = scale },
        enabled = enabled, shape = CircleShape, interactionSource = interaction,
        colors = ButtonDefaults.buttonColors(if (primary) CodaRed else ink.copy(alpha = .08f),
            if (primary) Color.White else ink),
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 8.dp)) {
        Icon(icon, null, Modifier.size(19.dp))
        Spacer(Modifier.width(6.dp))
        Text(label, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

private suspend fun loadReportImages(context: Context, report: ListeningReport, hero: Bitmap?): Map<String, Bitmap> = coroutineScope {
    val first = report.songs.firstOrNull()?.item?.artwork
    val urls = report.songs.take(5).mapNotNull { it.item.artwork } +
        report.artists.take(3).mapNotNull { report.artistCover(it.item) }
    urls.distinct().map { url ->
        async(Dispatchers.IO) {
            if (url == first && hero != null) return@async url to hero
            runRequest {
                val size = if (url == first) 480 else 240
                val source = OfflineMetadataStore.obtain(context).artworkFile(url) ?: coverUrl(url, size)
                val request = ImageRequest.Builder(context).data(source)
                    .allowHardware(false).size(size, size).build()
                context.imageLoader.execute(request).image?.toBitmap()
            }.getOrNull()?.let { url to it }
        }
    }.awaitAll().filterNotNull().toMap()
}

internal fun writeReportPng(image: Bitmap, output: OutputStream) {
    check(image.compress(Bitmap.CompressFormat.PNG, 100, output))
}

internal fun reportShareIntent(context: Context, image: Bitmap): Intent {
    val dir = File(context.cacheDir, "report-cards").apply { mkdirs() }
    dir.listFiles()?.filter { System.currentTimeMillis() - it.lastModified() > 86_400_000L }?.forEach { it.delete() }
    val file = File.createTempFile("Coda-", ".png", dir)
    file.outputStream().use { writeReportPng(image, it) }
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.reports", file)
    return Intent(Intent.ACTION_SEND).setType("image/png").putExtra(Intent.EXTRA_STREAM, uri).apply {
        clipData = ClipData.newRawUri(context.getString(R.string.report_card_share), uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
}
