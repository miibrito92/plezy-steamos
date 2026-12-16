package com.edde746.plezy.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.edde746.plezy.presentation.player.ChannelBannerUi
import com.edde746.plezy.presentation.player.ControlsScrim
import com.edde746.plezy.strings.T
import com.edde746.plezy.ui.probe.layoutProbe
import com.edde746.plezy.ui.theme.PlezyColors

/**
 * steamos fork: the live channel banner (as the 2.26 fork's, TiviMate's): the channel's logo, number and name over its
 * guide group, the airing on now with its times and progress, and what follows. On black, darker over an HDR picture
 * ([hdr], [ControlsScrim]). Screen readers announce it as it changes. Harness name: `player.channelBanner`.
 */
@Composable
internal fun ChannelBanner(banner: ChannelBannerUi, hdr: Boolean, modifier: Modifier = Modifier) {
    Surface(
        modifier.widthIn(max = 920.dp).fillMaxWidth().layoutProbe("player.channelBanner"),
        shape = RoundedCornerShape(20.dp),
        color = Color.Black.copy(alpha = ControlsScrim.alpha(0.72f, hdr)),
        contentColor = PlezyColors.OnVideo,
    ) {
        Row(
            Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }.padding(20.dp),
            horizontalArrangement = Arrangement.spacedBy(20.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier.size(128.dp, 72.dp).clip(RoundedCornerShape(10.dp)).background(Color.White.copy(alpha = 0.08f)),
                contentAlignment = Alignment.Center,
            ) {
                banner.logoUrl?.let { AsyncImage(it, contentDescription = null, Modifier.padding(8.dp), contentScale = ContentScale.Fit) }
            }
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    banner.number?.let {
                        Text(it, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, color = PlezyColors.OnVideo.copy(alpha = 0.7f))
                    }
                    Text(banner.name, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    banner.group?.let {
                        Text(it, style = MaterialTheme.typography.bodyMedium, color = PlezyColors.OnVideo.copy(alpha = 0.6f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                Spacer(Modifier.height(8.dp))
                val now = banner.now
                if (now == null) {
                    Text(T.liveTv.unknownProgram, style = MaterialTheme.typography.titleMedium, color = PlezyColors.OnVideo.copy(alpha = 0.7f))
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(now, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        banner.nowTimes?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = PlezyColors.OnVideo.copy(alpha = 0.7f)) }
                    }
                    banner.progress?.let { progress ->
                        Spacer(Modifier.height(6.dp))
                        LinearProgressIndicator(
                            progress = { progress },
                            modifier = Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp)),
                            color = PlezyColors.OnVideo,
                            trackColor = PlezyColors.OnVideo.copy(alpha = 0.2f),
                            drawStopIndicator = {},
                        )
                    }
                }
                banner.next?.let { next ->
                    Spacer(Modifier.height(8.dp))
                    Text(
                        listOfNotNull(banner.nextTime, next).joinToString("  "),
                        style = MaterialTheme.typography.bodyMedium,
                        color = PlezyColors.OnVideo.copy(alpha = 0.7f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
