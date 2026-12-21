package voice.core.playback.player

import android.os.Looper
import androidx.datastore.core.DataStore
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.PlayerMessage
import dev.zacsweers.metro.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import voice.core.common.resolveChapterName
import voice.core.data.Book
import voice.core.data.BookContent
import voice.core.data.BookId
import voice.core.data.Chapter
import voice.core.data.ChapterMark
import voice.core.data.ListeningEventType
import voice.core.data.markForPosition
import voice.core.data.repo.BookRepository
import voice.core.data.repo.ChapterRepo
import voice.core.data.store.AutoRewindAmountStore
import voice.core.data.store.CurrentBookStore
import voice.core.data.store.GlobalVolumeGainStore
import voice.core.data.store.SeekTimeStore
import voice.core.logging.api.Logger
import voice.core.playback.ChapterMarkChangeNotifier
import voice.core.playback.history.ListeningEventRecorder
import voice.core.playback.history.PlaybackIntentHolder
import voice.core.playback.misc.Decibel
import voice.core.playback.misc.VolumeGain
import voice.core.playback.session.MediaId
import voice.core.playback.session.MediaItemProvider
import voice.core.playback.session.toMediaIdOrNull
import voice.core.sleeptimer.SleepTimer
import voice.core.sleeptimer.SleepTimerState
import java.time.Instant
import kotlin.time.Duration.Companion.ZERO
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@Inject
class VoicePlayer(
  private val player: Player,
  private val repo: BookRepository,
  @CurrentBookStore
  private val currentBookStoreId: DataStore<BookId?>,
  @SeekTimeStore
  private val seekTimeStore: DataStore<Int>,
  @AutoRewindAmountStore
  private val autoRewindAmountStore: DataStore<Int>,
  private val mediaItemProvider: MediaItemProvider,
  private val scope: CoroutineScope,
  private val chapterRepo: ChapterRepo,
  private val volumeGain: VolumeGain,
  @GlobalVolumeGainStore
  private val globalVolumeGainStore: DataStore<Float?>,
  private val sleepTimer: SleepTimer,
  private val intentHolder: PlaybackIntentHolder,
  private val listeningEventRecorder: ListeningEventRecorder,
  private val chapterMarkChangeNotifier: ChapterMarkChangeNotifier,
) : ForwardingPlayer(player) {

  private var currentBook: Book? = null
  private var bookSettingsJob: Job? = null
  private val bookTitle = MutableStateFlow<String?>(null)
  internal val singleFileTitle = bookTitle.asStateFlow()
  private var pendingGainChanges = 0
  private var latestGainChange: Triple<BookId, Decibel, Boolean>? = null
  private var currentChapterNameOverrides = emptyMap<Pair<String, Long>, String>()

  init {
    player.addListener(
      object : Player.Listener {
        override fun onPositionDiscontinuity(
          oldPosition: Player.PositionInfo,
          newPosition: Player.PositionInfo,
          reason: Int,
        ) {
          chapterMarkChangeNotifier.notifyChanged()
        }
      },
    )
  }

  internal fun currentBookChapterDurations(): List<Long> {
    return currentBook?.chapters?.map { it.duration }.orEmpty()
  }

  internal fun currentChapterMark(): ChapterMark? {
    return currentChapterMarkInfo()?.mark
  }

  internal fun currentChapterMarkInfo(): CurrentChapterMarkInfo? {
    val book = currentBook ?: return null
    val chapterIndex = player.currentMediaItemIndex
    val chapter = book.chapters.getOrNull(chapterIndex) ?: return null
    val position = player.currentPosition.takeUnless { it == C.TIME_UNSET } ?: return null
    val mark = chapter.markForPosition(position)
    val markIndex = chapter.chapterMarks.indexOf(mark).takeIf { it >= 0 } ?: return null
    return CurrentChapterMarkInfo(
      mark = mark,
      number = book.chapters.take(chapterIndex).sumOf { it.chapterMarks.size } + markIndex + 1,
      total = book.chapters.sumOf { it.chapterMarks.size },
      name = resolveChapterName(
        rawName = mark.name.orEmpty(),
        offset = book.content.chapterNameOffset,
        override = currentChapterNameOverrides[Pair(chapter.id.value, mark.startMs)],
      ),
    )
  }

  fun forceSeekToNext() {
    // Tag as a next-chapter (Next) seek so the recorder can label the resulting discontinuity.
    intentHolder.pendingSeekIntent = ListeningEventType.Next
    scope.launch {
      val bookId = currentBookStoreId.data.first() ?: return@launch
      val book = repo.get(bookId) ?: return@launch
      val chapterIndex = player.currentMediaItemIndex
      val chapter = book.chapters.getOrNull(chapterIndex) ?: return@launch
      val marks = chapter.chapterMarks
      val currentMarkIndex = marks.indexOfFirst { mark ->
        player.currentPosition in mark.startMs..mark.endMs
      }
      val nextMark = marks.getOrNull(currentMarkIndex + 1)
      if (nextMark != null) {
        player.seekTo(nextMark.startMs)
      } else {
        val nextChapterIndex = chapterIndex + 1
        if (nextChapterIndex < book.chapters.size) {
          player.seekTo(nextChapterIndex, 0L)
        }
      }
    }
  }

  private suspend fun MediaItem.chapter(): Chapter? {
    val mediaId = mediaId.toMediaIdOrNull() ?: return null
    if (mediaId !is MediaId.Chapter) return null
    return chapterRepo.get(mediaId.chapterId)
  }

  fun forceSeekToPrevious() {
    // Tag as a previous-chapter (Previous) seek so the recorder can label the resulting discontinuity.
    intentHolder.pendingSeekIntent = ListeningEventType.Previous
    scope.launch {
      val bookId = currentBookStoreId.data.first() ?: return@launch
      val book = repo.get(bookId) ?: return@launch
      val chapterIndex = player.currentMediaItemIndex
      val chapter = book.chapters.getOrNull(chapterIndex) ?: return@launch
      val marks = chapter.chapterMarks
      val currentPosition = player.currentPosition
      val currentMark = marks.firstOrNull { mark ->
        currentPosition in mark.startMs..mark.endMs
      } ?: marks.last()

      if (currentPosition - currentMark.startMs > THRESHOLD_FOR_BACK_SEEK_MS) {
        player.seekTo(currentMark.startMs)
      } else {
        val currentMarkIndex = marks.indexOf(currentMark)
        val previousMark = marks.getOrNull(currentMarkIndex - 1)
        if (previousMark != null) {
          player.seekTo(previousMark.startMs)
        } else {
          if (chapterIndex > 0) {
            val previousChapterIndex = chapterIndex - 1
            val previousChapterMarks = book.chapters.getOrNull(previousChapterIndex)?.chapterMarks
              ?: return@launch
            player.seekTo(previousChapterIndex, previousChapterMarks.last().startMs)
          } else {
            player.seekTo(0)
          }
        }
      }
    }
  }

  override fun getAvailableCommands(): Player.Commands {
    // On Android 13, the notification always shows the "skip to next" and "skip to previous"
    // actions. They are also used by Bluetooth headsets, so delegate them to chapter navigation.
    // The player only advertises next/previous item at playlist boundaries when a neighbouring
    // item exists. Advertise them consistently so the chapter controls remain visible.
    return super.getAvailableCommands()
      .buildUpon()
      .addAll(
        COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
        COMMAND_SEEK_TO_PREVIOUS,
        COMMAND_SEEK_TO_NEXT,
        COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
      )
      .build()
  }

  override fun seekToPreviousMediaItem() {
    forceSeekToPrevious()
  }

  override fun seekToNextMediaItem() {
    forceSeekToNext()
  }

  override fun seekToPrevious() {
    forceSeekToPrevious()
  }

  override fun seekToNext() {
    forceSeekToNext()
  }

  override fun seekBack() {
    // Tag as a rewind (Back) seek so the recorder can label the resulting discontinuity.
    intentHolder.pendingSeekIntent = ListeningEventType.Back
    sleepTimer.reset()
    scope.launch {
      val skipAmount = seekTimeStore.data.first().seconds

      val currentPosition = player.currentPosition.takeUnless { it == C.TIME_UNSET }
        ?.milliseconds
        ?.coerceAtLeast(ZERO)
        ?: return@launch

      val newPosition = currentPosition - skipAmount
      if (newPosition < ZERO) {
        val previousMediaItemIndex = previousMediaItemIndex.takeUnless { it == C.INDEX_UNSET }
        if (previousMediaItemIndex == null) {
          player.seekTo(0)
        } else {
          val previousMediaItem = player.getMediaItemAt(previousMediaItemIndex)
          val chapter = previousMediaItem.chapter() ?: return@launch
          val previousMediaItemDuration = chapter.duration.milliseconds
          player.seekTo(previousMediaItemIndex, (previousMediaItemDuration - newPosition.absoluteValue).inWholeMilliseconds)
        }
      } else {
        player.seekTo(newPosition.inWholeMilliseconds)
      }
    }
  }

  override fun seekForward() {
    // Tag as a fast-forward (Forward) seek so the recorder can label the resulting discontinuity.
    intentHolder.pendingSeekIntent = ListeningEventType.Forward
    sleepTimer.reset()
    scope.launch {
      val skipAmount = seekTimeStore.data.first().seconds

      val currentPosition = player.currentPosition.takeUnless { it == C.TIME_UNSET }
        ?.milliseconds
        ?.coerceAtLeast(ZERO)
        ?: return@launch
      val newPosition = currentPosition + skipAmount

      val duration = player.duration.takeUnless { it == C.TIME_UNSET }
        ?.milliseconds
        ?: return@launch

      if (newPosition > duration) {
        val nextMediaItemIndex = nextMediaItemIndex.takeUnless { it == C.INDEX_UNSET }
          ?: return@launch
        player.seekTo(nextMediaItemIndex, (duration - newPosition).absoluteValue.inWholeMilliseconds)
      } else {
        player.seekTo(newPosition.inWholeMilliseconds)
      }
    }
  }

  override fun play() {
    playWhenReady = true
  }

  override fun setPlayWhenReady(playWhenReady: Boolean) {
    Logger.d("setPlayWhenReady=$playWhenReady")
    if (playWhenReady) {
      updateLastPlayedAt()
    } else {
      val currentPosition = player.currentPosition.takeUnless { it == C.TIME_UNSET }?.milliseconds ?: ZERO
      // Stash the true end position before any rewind seek moves it; the recorder reads this on pause.
      intentHolder.pendingPauseEndPositionMs = currentPosition.inWholeMilliseconds
      if (intentHolder.stoppedBySleepTimer) {
        // The sleep-timer flow performs its own rewind right after this pause. Skip the auto-rewind
        // (the user would be rewound twice) and suppress that upcoming seek's transport row.
        intentHolder.suppressNextSeek = true
      } else if (currentPosition > ZERO) {
        val autoRewindAmount = runBlocking { autoRewindAmountStore.data.first().seconds }
        // A seek even to the same timestamp can move playback in a variable-bitrate MP3.
        if (autoRewindAmount > ZERO) {
          intentHolder.suppressNextSeek = true
          seekTo((currentPosition - autoRewindAmount).coerceAtLeast(ZERO).inWholeMilliseconds)
        }
      }
    }
    super.setPlayWhenReady(playWhenReady)
  }

  override fun pause() {
    playWhenReady = false
  }

  private fun updateLastPlayedAt() {
    scope.launch {
      currentBookStoreId.data.first()?.let { bookId ->
        repo.updateBook(bookId) {
          val lastPlayedAt = Instant.now()
          Logger.v("Update ${it.name}: lastPlayedAt to $lastPlayedAt")
          it.copy(lastPlayedAt = lastPlayedAt)
        }
      }
    }
  }

  override fun getPlaybackState(): Int = when (val state = super.getPlaybackState()) {
    // redirect buffering to ready to prevent visual artifacts on seeking
    STATE_BUFFERING -> STATE_READY
    else -> state
  }

  override fun setMediaItem(
    mediaItem: MediaItem,
    startPositionMs: Long,
  ) {
    setBook(mediaItem)
  }

  override fun setMediaItem(
    mediaItem: MediaItem,
    resetPosition: Boolean,
  ) {
    setBook(mediaItem)
  }

  override fun setMediaItems(mediaItems: List<MediaItem>) {
    val first = mediaItems.firstOrNull() ?: return
    setBook(first)
  }

  override fun setMediaItems(
    mediaItems: List<MediaItem>,
    resetPosition: Boolean,
  ) {
    val first = mediaItems.firstOrNull() ?: return
    setBook(first)
  }

  override fun setMediaItem(mediaItem: MediaItem) {
    setBook(mediaItem)
  }

  override fun setMediaItems(
    mediaItems: List<MediaItem>,
    startIndex: Int,
    startPositionMs: Long,
  ) {
    val first = mediaItems.firstOrNull() ?: return
    setBook(first)
  }

  private fun setBook(mediaItem: MediaItem) {
    Logger.v("setBook(${mediaItem.mediaId})")
    val mediaId = mediaItem.mediaId.toMediaIdOrNull()
    if (mediaId != null) {
      if (mediaId is MediaId.Book) {
        // Close any open session that belongs to a different book BEFORE the timeline swap, so
        // its time is billed to the book that was actually playing (BookSwitch end reason).
        listeningEventRecorder.onBookSwitch(mediaId.id)
        val bookWithChapters = runBlocking {
          val book = repo.get(mediaId.id) ?: return@runBlocking null
          currentChapterNameOverrides = mediaItemProvider.overrideMapFor(book.id)
          val pending = latestGainChange.takeIf { pendingGainChanges > 0 }
          Triple(
            book,
            mediaItemProvider.chapters(book, currentChapterNameOverrides),
            pending?.let { (id, gain, remember) ->
              if (remember || id == book.id) gain.value else book.content.gain
            } ?: globalVolumeGainStore.data.first() ?: book.content.gain,
          )
        }
        if (bookWithChapters != null) {
          val (book, chapters, gain) = bookWithChapters
          currentBook = book
          player.setPlaybackSpeed(book.content.playbackSpeed)
          setSkipSilenceEnabled(book.content.skipSilence)
          volumeGain.gain = Decibel(gain)
          bookSettingsJob?.cancel()
          bookTitle.value = book.content.name.takeIf { chapters.size == 1 }
          bookSettingsJob = scope.launch {
            combine(repo.flow(book.id), globalVolumeGainStore.data) { savedBook, globalGain ->
              val content = savedBook?.content ?: book.content
              content.name to (globalGain ?: content.gain)
            }.distinctUntilChanged().collectLatest { (name, _) ->
              if (chapters.size == 1) bookTitle.value = name
              refreshVolumeGain()
            }
          }
          player.setMediaItems(
            chapters,
            book.content.currentChapterIndex,
            book.content.positionInChapter,
          )
          registerChapterMarkCallbacks(book.id, book.chapters)
        }
      } else {
        Logger.w("Unexpected mediaId=$mediaId")
      }
    }
  }

  private fun registerChapterMarkCallbacks(
    bookId: BookId,
    chapters: List<Chapter>,
  ) {
    if (player is ExoPlayer) {
      val boundaryHandler = PlayerMessage.Target { _, payload ->
        if (payload is ChapterPausePayload) {
          chapterMarkChangeNotifier.notifyChanged()
        }
        if (payload is ChapterPausePayload &&
          payload != ChapterPausePayload.Zero &&
          sleepTimer.state.value is SleepTimerState.Enabled.WithEndOfChapter
        ) {
          Logger.v("Chapter mark reached at $payload, pausing as per sleep timer")
          // These messages are registered with setDeleteAfterDelivery(false) and so fire again if
          // playback re-crosses the mark; the id lets the timer count each boundary only once.
          sleepTimer.onChapterBoundaryReached(boundaryId = "${bookId.value}:${payload.chapterIndex}:${payload.positionMs}")
          if (sleepTimer.state.value == SleepTimerState.Disabled) {
            // Direct writes are safe: this handler runs on the media3 main looper, same as the recorder.
            // Flags first: stash where listening actually stopped BEFORE the boundary seek moves the
            // position, and suppress that seek so it doesn't log as a user SetPosition.
            intentHolder.stoppedBySleepTimer = true
            intentHolder.requireSleepResumeConfirmation()
            intentHolder.pendingPauseEndPositionMs = player.currentPosition.takeUnless { it == C.TIME_UNSET }
            intentHolder.suppressNextSeek = true
            player.seekTo(payload.chapterIndex, payload.positionMs)
            player.pause()
          }
        }
      }
      chapters.forEachIndexed { chapterIndex, chapter ->
        chapter.chapterMarks.forEach { chapterMark ->
          player.createMessage(boundaryHandler)
            .setPosition(chapterIndex, chapterMark.startMs + 1)
            .setPayload(ChapterPausePayload(chapterIndex, chapterMark.startMs))
            .setDeleteAfterDelivery(false)
            .setLooper(Looper.getMainLooper())
            .send()
        }
      }
    }
  }

  private data class ChapterPausePayload(
    val chapterIndex: Int,
    val positionMs: Long,
  ) {
    companion object {
      val Zero = ChapterPausePayload(0, 0L)
    }
  }

  override fun setPlaybackParameters(playbackParameters: PlaybackParameters) {
    super.setPlaybackParameters(playbackParameters)
    scope.launch {
      updateBook { it.copy(playbackSpeed = playbackParameters.speed) }
    }
  }

  fun setSkipSilenceEnabled(enabled: Boolean) {
    scope.launch {
      updateBook { it.copy(skipSilence = enabled) }
    }
    if (player is ExoPlayer) {
      player.skipSilenceEnabled = enabled
    }
  }

  suspend fun setGain(
    gain: Decibel,
    remember: Boolean = false,
  ) {
    volumeGain.gain = gain
    val bookId = currentBook?.id ?: return
    latestGainChange = Triple(bookId, gain, remember)
    pendingGainChanges++
    try {
      // Finish an accepted save even when swipe-away cancels the playback scope.
      withContext(NonCancellable) {
        globalVolumeGainStore.updateData {
          if (!remember) repo.updateBook(bookId) { it.copy(gain = gain.value) }
          if (remember) gain.value else null
        }
      }
    } finally {
      pendingGainChanges--
      if (currentCoroutineContext().isActive) refreshVolumeGain()
    }
  }

  private suspend fun refreshVolumeGain() {
    val book = currentBook ?: return
    if (pendingGainChanges != 0) return
    val gain = globalVolumeGainStore.data.first() ?: repo.get(book.id)?.content?.gain ?: book.content.gain
    if (pendingGainChanges == 0 && currentBook?.id == book.id) volumeGain.gain = Decibel(gain)
  }

  private suspend fun updateBook(update: (BookContent) -> BookContent) {
    val bookId = currentBookStoreId.data.first() ?: return
    repo.updateBook(bookId, update)
  }
}

internal data class CurrentChapterMarkInfo(
  val mark: ChapterMark,
  val number: Int,
  val total: Int,
  val name: String,
)

private const val THRESHOLD_FOR_BACK_SEEK_MS = 2000
