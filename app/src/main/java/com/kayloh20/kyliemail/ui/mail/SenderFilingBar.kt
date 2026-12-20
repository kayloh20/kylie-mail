package com.kayloh20.kyliemail.ui.mail

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * File Sender's progress, above the notices at the bottom: a moving bar while iCloud finds the
 * sender's mail, then how many have been filed as they go.
 */
@Composable
fun SenderFilingBar(progress: SenderFilingProgress, modifier: Modifier = Modifier) {
    val text = when (progress) {
        is SenderFilingProgress.Finding -> "Finding mail from ${progress.sender}…"
        is SenderFilingProgress.Filing ->
            "Filing mail from ${progress.sender} to ${progress.targetName}: ${"%,d".format(progress.done)} of ${"%,d".format(progress.total)}"
    }
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.inverseSurface,
        contentColor = MaterialTheme.colorScheme.inverseOnSurface,
        shadowElevation = 6.dp,
        modifier = modifier
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .widthIn(max = 520.dp)
            .fillMaxWidth()
            .semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(text, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            val track = MaterialTheme.colorScheme.inverseOnSurface.copy(alpha = 0.24f)
            val bar = MaterialTheme.colorScheme.inversePrimary
            when (progress) {
                is SenderFilingProgress.Finding -> LinearProgressIndicator(Modifier.fillMaxWidth(), color = bar, trackColor = track)
                is SenderFilingProgress.Filing -> LinearProgressIndicator(
                    progress = { if (progress.total == 0) 0f else progress.done.toFloat() / progress.total },
                    modifier = Modifier.fillMaxWidth(),
                    color = bar,
                    trackColor = track,
                )
            }
        }
    }
}
