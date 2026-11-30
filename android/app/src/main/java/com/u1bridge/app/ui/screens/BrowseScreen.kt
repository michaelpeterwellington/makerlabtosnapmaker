package com.u1bridge.app.ui.screens

import android.view.ViewGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.u1bridge.app.R
import com.u1bridge.app.capture.MakerWorldBrowser
import com.u1bridge.app.jobs.Tone
import com.u1bridge.app.ui.components.IssueCard
import com.u1bridge.app.ui.components.Note
import com.u1bridge.app.ui.components.SectionCard

/** MakerWorld as-is in a WebView, with the native "Print on U1" button on model pages. */
@Composable
fun BrowseScreen(browser: MakerWorldBrowser, padding: PaddingValues) {
    val modelId by browser.modelId.collectAsStateWithLifecycle()
    val armed by browser.armed.collectAsStateWithLifecycle()
    val busy by browser.busy.collectAsStateWithLifecycle()
    val offer by browser.offer.collectAsStateWithLifecycle()
    val progress by browser.pageProgress.collectAsStateWithLifecycle()

    Box(Modifier.fillMaxSize().padding(padding)) {
        AndroidView(
            factory = {
                // One WebView for the app's lifetime: keep it across tab switches.
                browser.webView.also { (it.parent as? ViewGroup)?.removeView(it) }
            },
            modifier = Modifier.fillMaxSize(),
        )
        if (progress in 1..99) LinearProgressIndicator(progress = { progress / 100f }, modifier = Modifier.fillMaxWidth())

        Column(
            Modifier.align(Alignment.BottomCenter).padding(16.dp).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            horizontalAlignment = Alignment.End,
        ) {
            busy?.let { msg ->
                SectionCard {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        Text(msg)
                    }
                }
            }
            offer?.let { o ->
                IssueCard(Tone.OK, "Send ${o.name.removeSuffix(".3mf")} to the U1?") {
                    Note("The page started a 3MF download.")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { browser.acceptOffer() }) { Text("Print on U1") }
                        TextButton(onClick = { browser.dismissOffer() }) { Text("Dismiss") }
                    }
                }
            }
            if (armed) {
                IssueCard(Tone.WARN, "Now tap Download → 3MF on the page") {
                    Text("The app catches the file as it downloads.")
                    TextButton(onClick = { browser.disarm() }) { Text("Cancel") }
                }
            }
            if (modelId != null && !armed && busy == null) {
                ExtendedFloatingActionButton(
                    onClick = { browser.arm() },
                    icon = { Icon(painterResource(R.drawable.ic_print), contentDescription = null) },
                    text = { Text("Print on U1") },
                )
            }
        }
    }
}
