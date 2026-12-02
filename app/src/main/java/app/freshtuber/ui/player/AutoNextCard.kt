package app.freshtuber.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.freshtuber.R
import app.freshtuber.player.AutoNext
import coil3.compose.AsyncImage

/**
 * Over the ended video: which video comes next and in how many seconds. A tap on the card
 * starts it now; the cross closes the card and the next video does not start. The cross sits
 * in the lower corner on the hand's side, where the thumb reaches it.
 */
@Composable
internal fun AutoNextCard(next: AutoNext, onPlayNow: () -> Unit, onCancel: () -> Unit, left: Boolean, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize().background(Color.Black.copy(alpha = .72f)).clickable(onClick = onPlayNow)) {
        Row(Modifier.align(Alignment.Center).widthIn(max = 420.dp).padding(horizontal = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            AsyncImage(model = next.video.thumbnailUrl, contentDescription = null, contentScale = ContentScale.Crop,
                modifier = Modifier.size(width = 112.dp, height = 63.dp).clip(RoundedCornerShape(8.dp)).background(Color.DarkGray))
            Column(Modifier.weight(1f, fill = false)) {
                Text(stringResource(R.string.player_auto_next, next.secondsLeft), color = Color.White.copy(alpha = .8f),
                    style = MaterialTheme.typography.labelLarge)
                Text(next.video.title, color = Color.White, style = MaterialTheme.typography.titleSmall,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                next.video.channelName?.let {
                    Text(it, color = Color.White.copy(alpha = .7f), style = MaterialTheme.typography.bodySmall, maxLines = 1,
                        overflow = TextOverflow.Ellipsis)
                }
            }
        }
        IconButton(onClick = onCancel, modifier = Modifier.align(if (left) Alignment.BottomStart else Alignment.BottomEnd).padding(4.dp)) {
            Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.player_auto_next_cancel), tint = Color.White)
        }
    }
}
