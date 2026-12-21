package voice.features.playbackScreen.view

import androidx.compose.animation.SharedTransitionScope
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Bedtime
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import voice.core.data.BookId
import voice.core.strings.R
import voice.core.ui.ImmutableFile
import voice.core.ui.formatTime
import voice.core.ui.jacketFront
import voice.features.playbackScreen.BookPlayViewState

@Composable
internal fun CoverRow(
  bookId: BookId,
  sharedTransitionScope: SharedTransitionScope?,
  cover: ImmutableFile?,
  bookJacket: Boolean,
  glow: Boolean,
  playing: Boolean,
  sleepTimerState: BookPlayViewState.SleepTimerViewState,
  onPlayClick: () -> Unit,
  modifier: Modifier = Modifier,
) {
  // A jacket shrinks to the largest 2:3 box that fits, so the sleep timer badge stays on it.
  Box(if (bookJacket) modifier.wrapContentSize().aspectRatio(2F / 3F, matchHeightConstraintsFirst = true) else modifier) {
    Cover(
      bookId = bookId,
      sharedTransitionScope = sharedTransitionScope,
      onDoubleClick = onPlayClick,
      cover = cover,
      bookJacket = bookJacket,
      playing = playing,
      glow = glow,
    )
    if (sleepTimerState is BookPlayViewState.SleepTimerViewState.Enabled) {
      val front = if (bookJacket) Modifier.jacketFront(compact = false) else Modifier
      Row(
        modifier = front.align(Alignment.TopEnd)
          .padding(4.dp)
          .background(Color.Black.copy(alpha = 0.65f), CircleShape)
          .semantics(mergeDescendants = true) {}
          .padding(horizontal = 12.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Icon(
          imageVector = Icons.Outlined.Bedtime,
          contentDescription = stringResource(R.string.settings_section_sleep_timer),
          modifier = Modifier.size(16.dp),
          tint = Color.White,
        )
        Text(
          text = when (sleepTimerState) {
            is BookPlayViewState.SleepTimerViewState.Enabled.WithDuration -> formatTime(
              timeMs = sleepTimerState.leftDuration.inWholeMilliseconds,
            )
            is BookPlayViewState.SleepTimerViewState.Enabled.WithEndOfChapter -> pluralStringResource(
              R.plurals.end_of_chapter_count,
              sleepTimerState.chaptersRemaining,
              sleepTimerState.chaptersRemaining,
            )
          },
          style = MaterialTheme.typography.labelLarge,
          color = Color.White,
        )
      }
    }
  }
}
