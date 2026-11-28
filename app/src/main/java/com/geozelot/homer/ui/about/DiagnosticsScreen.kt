package com.geozelot.homer.ui.about

import android.content.ClipData
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.geozelot.homer.R
import com.geozelot.homer.ui.components.HomerTextButton
import com.geozelot.homer.ui.components.ScreenInset
import com.geozelot.homer.ui.theme.Muted
import com.geozelot.homer.ui.theme.Parchment
import com.geozelot.homer.ui.theme.SerifTitle
import com.geozelot.homer.ui.theme.Surface1
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * On-device log viewer, so diagnostics can be captured without adb. An app can read its **own**
 * process logs via `logcat -d` with no special permission; this grabs the recent lines and offers
 * Copy / Share so the user can paste them into a bug report.
 */
@Composable
fun DiagnosticsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var reloadKey by remember { mutableIntStateOf(0) }
    val log by produceState(initialValue = stringResource(R.string.diag_reading_logs), reloadKey) {
        value = captureLog(context)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = ScreenInset),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.action_back), tint = Muted)
            }
            Text(stringResource(R.string.diag_title), style = SerifTitle.copy(fontSize = 22.sp), color = Parchment, modifier = Modifier.padding(start = 4.dp))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            HomerTextButton(onClick = {
                scope.launch {
                    clipboard.setClipEntry(ClipData.newPlainText(resources.getString(R.string.diag_title), log).toClipEntry())
                }
            }) { Text(stringResource(R.string.action_copy)) }
            HomerTextButton(onClick = {
                val intent = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, log)
                context.startActivity(Intent.createChooser(intent, resources.getString(R.string.diag_share_chooser)))
            }) { Text(stringResource(R.string.action_share)) }
            HomerTextButton(onClick = { reloadKey++ }) { Text(stringResource(R.string.action_refresh)) }
        }
        Text(
            stringResource(R.string.diag_warning),
            color = Muted,
            fontSize = 11.sp,
            modifier = Modifier.padding(bottom = 8.dp),
        )
        Text(
            text = log,
            color = Parchment,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.sp,
            modifier = Modifier
                .fillMaxSize()
                .clip(RoundedCornerShape(8.dp))
                .background(Surface1)
                .padding(10.dp)
                .verticalScroll(rememberScrollState())
                .horizontalScroll(rememberScrollState()),
        )
    }
}

/**
 * Reads the app's own recent logcat (no permission needed for own-process logs), filtered to
 * Homer's own tags at every level plus warnings/errors from anything else — so the useful lines
 * (scan/download/sync progress, WorkManager failures, crashes) aren't buried under framework noise.
 *
 * [NOISY_TAGS] is silenced outright. Creating a media codec emits ~15 warning lines that carry no
 * information we can act on, and a metadata sweep creates one per file: a 1200-line window filled
 * up in seconds and held ZERO Homer lines, which is exactly when the log is wanted. Silencing them
 * is what makes this screen usable during a scan or a length pass.
 */
private suspend fun captureLog(context: Context): String = withContext(Dispatchers.IO) {
    // Later specs win, so the silences must follow the `*:W` default they override.
    val filterSpec = HOMER_TAGS.map { "$it:V" } + "*:W" + NOISY_TAGS.map { "$it:S" }
    runCatching {
        val process = Runtime.getRuntime().exec(
            arrayOf("logcat", "-d", "-v", "time", "-t", "2000") + filterSpec.toTypedArray(),
        )
        redact(process.inputStream.bufferedReader().use { it.readText() })
    }.getOrElse { context.getString(R.string.diag_read_failed, it.message) }
        .ifBlank { context.getString(R.string.diag_empty) }
}

/**
 * Masks the two identifiers that shouldn't leave the device when a log is copied/shared: the
 * Nextcloud account name (in WebDAV paths) and the server scheme+host of any URL. Book/folder
 * names in the path portion are left in place (often needed to diagnose) — the UI warns about them.
 */
private fun redact(raw: String): String = raw
    .replace(Regex("""(/remote\.php/dav/files/)[^/\s]+"""), "$1<account>")
    // A public share's token IS its credential — it is the Basic-auth username on the WebDAV path,
    // and the last segment of the link a person pastes. Masked in both places it can appear.
    .replace(Regex("""(/public\.php/(?:dav|webdav)/files/)[^/\s]+"""), "$1<share>")
    .replace(Regex("""(/(?:index\.php/)?s/)[A-Za-z0-9]+"""), "$1<share>")
    .replace(Regex("""https?://[^/\s"']+"""), "https://<server>")

private val HOMER_TAGS = listOf(
    // Every tag a `Log.*` call in Homer uses. One missing here is a subsystem whose ordinary lines
    // never reach this screen: the updater, setup and the shared index were all absent, and a
    // report about any of them came back with nothing but warnings.
    "HomerAuth", "HomerScan", "HomerMeta", "HomerDownload",
    "HomerStore", "HomerSync", "HomerPlay", "HomerNet",
    "HomerIndex", "HomerUpdate", "HomerSetup", "HomerUI",
    "HomerDocs", "HomerTemplate", "HomerSettings", "HomerProgress", "HomerDav",
)

/**
 * Framework tags that log at W/E per media codec instance and drown everything else out.
 *
 * `.geozelot.homer` is not one of Homer's own tags — it is the native media stack tagging with the
 * truncated process name ("Failed to query component interface..."). Homer's Kotlin logging only
 * ever uses [HOMER_TAGS], so silencing it loses nothing of ours.
 */
private val NOISY_TAGS = listOf(
    "Codec2Client", "CCodec", "CCodecConfig", "CCodecBufferChannel",
    "LoudnessCodecController", "MediaCodec", "MessageQueue", ".geozelot.homer",
    // WorkManager's job service on Android 16 warns "onNetworkChanged() not implemented" on every
    // network change, several a minute on a moving phone; it is WorkManager's to fix and says nothing.
    "JobService",
)
