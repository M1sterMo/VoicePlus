package voice.core.playback

import android.content.ComponentName
import android.content.Context
import androidx.datastore.core.DataStore
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.guava.asDeferred
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import voice.core.data.BookId
import voice.core.data.ChapterId
import voice.core.data.ListeningEventType
import voice.core.data.repo.BookRepository
import voice.core.data.store.CurrentBookStore
import voice.core.logging.api.Logger
import voice.core.playback.misc.Decibel
import voice.core.playback.session.CustomCommand
import voice.core.playback.session.MediaId
import voice.core.playback.session.MediaItemProvider
import voice.core.playback.session.PlaybackService
import voice.core.playback.session.sendCustomCommand
import voice.core.playback.session.toMediaIdOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

@SingleIn(AppScope::class)
@Inject
class PlayerController(
  private val context: Context,
  @CurrentBookStore
  private val currentBookStoreId: DataStore<BookId?>,
  private val bookRepository: BookRepository,
  private val mediaItemProvider: MediaItemProvider,
) {

  private val connection = MediaControllerConnection {
    MediaController
      .Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java)))
      .buildAsync()
      .asDeferred()
  }
  private val scope = CoroutineScope(Dispatchers.Main.immediate)
  private val gainChanges = mutableListOf<Job>()

  fun pauseIfCurrentBookDifferentFrom(id: BookId) {
    scope.launch {
      val controller = awaitConnect() ?: return@launch
      val currentBookId = controller.currentBookId()
      if (currentBookId != null && currentBookId != id) {
        controller.pause()
      }
    }
  }

  /** Used when a book leaves the library, so playback doesn't continue on a removed (possibly deleted) book. */
  fun pauseIfCurrentBookIs(id: BookId) {
    scope.launch {
      val controller = awaitConnect() ?: return@launch
      if (controller.currentBookId() == id) {
        controller.pause()
      }
    }
  }

  fun setPosition(
    time: Long,
    id: ChapterId,
    tag: ListeningEventType? = null,
  ) = executeAfterPrepare { controller ->
    val bookId = currentBookStoreId.data.first() ?: return@executeAfterPrepare
    val book = bookRepository.get(bookId) ?: return@executeAfterPrepare
    val index = book.chapters.indexOfFirst { it.id == id }
    if (index != -1) {
      if (tag != null) {
        // Must precede the seek so the recorder labels the discontinuity (same binder FIFO).
        controller.sendCustomCommand(CustomCommand.TagNextSeek(tag.id))
      }
      controller.seekTo(index, time)
    }
  }

  suspend fun currentPlaybackSnapshot(): Pair<BookId?, Boolean>? {
    val controller = awaitConnect() ?: return null
    return controller.currentBookId() to controller.isPlaying
  }

  fun playPauseForBook(bookId: BookId) {
    scope.launch {
      val controller = awaitConnect() ?: return@launch
      val playingId = controller.currentBookId()
      when {
        playingId == bookId && controller.isPlaying -> controller.pause()
        playingId == bookId && !controller.isPlaying -> {
          if (maybePrepare(controller)) controller.play()
        }
        else -> {
          currentBookStoreId.updateData { bookId }
          if (maybePrepare(controller)) controller.play()
        }
      }
    }
  }

  fun skipSilence(skip: Boolean) = executeAfterPrepare { controller ->
    controller.sendCustomCommand(CustomCommand.SetSkipSilence(skip))
  }

  // The broadcast stays alive until the loaded book can accept the skip. Never issue Play here.
  internal suspend fun skipFromWidget(forward: Boolean) {
    val controller = awaitConnect() ?: return
    val bookId = currentBookStoreId.data.first() ?: return
    if (controller.playWhenReady && (controller.playbackState == Player.STATE_ENDED || controller.playerError != null)) {
      controller.pause()
    }
    if (!maybePrepare(controller)) return
    controller.skipWhenReady(bookId, forward)
  }

  fun fastForward() = executeAfterPrepare { controller ->
    controller.seekForward()
  }

  fun rewind() = executeAfterPrepare { controller ->
    controller.seekBack()
  }

  fun previous() = executeAfterPrepare { controller ->
    controller.sendCustomCommand(CustomCommand.ForceSeekToPrevious)
  }

  fun next() = executeAfterPrepare { controller ->
    controller.sendCustomCommand(CustomCommand.ForceSeekToNext)
  }

  fun play() = executeAfterPrepare { controller ->
    controller.play()
  }

  fun playPause() = executeAfterPrepare { controller ->
    if (controller.isPlaying) {
      controller.pause()
    } else {
      controller.play()
    }
  }

  private suspend fun maybePrepare(controller: MediaController): Boolean {
    val bookId = currentBookStoreId.data.first() ?: return false
    if (controller.currentBookId() == bookId &&
      controller.playbackState in listOf(Player.STATE_READY, Player.STATE_BUFFERING)
    ) {
      return true
    }
    val book = bookRepository.get(bookId) ?: return false
    controller.setMediaItem(mediaItemProvider.mediaItem(book))
    controller.prepare()
    return true
  }

  fun pauseWithRewind(rewind: Duration) = executeAfterPrepare { controller ->
    controller.sendCustomCommand(CustomCommand.PauseWithRewind(rewind.inWholeMilliseconds))
  }

  fun setSpeed(speed: Float) = executeAfterPrepare { controller ->
    controller.setPlaybackSpeed(speed)
  }

  @IgnorableReturnValue
  fun setGain(
    gain: Decibel,
    remember: Boolean = false,
  ) = scope.launch {
    val controller = awaitConnect() ?: return@launch
    if (maybePrepare(controller)) controller.sendCustomCommand(CustomCommand.SetGain(gain, remember)).await()
  }.also {
    gainChanges.removeAll { job -> job.isCompleted }
    gainChanges.add(it)
  }

  suspend fun awaitGainChanges() {
    gainChanges.toList().joinAll()
  }

  fun setVolume(volume: Float) = executeAfterPrepare {
    require(volume in 0F..1F)
    it.volume = volume
  }

  suspend fun livePlaybackState(bookId: BookId? = null): LivePlaybackState? {
    val controller = awaitConnect() ?: return null
    return controller.livePlaybackStateSnapshot(bookId)
  }

  fun livePlaybackStateFlow(bookId: BookId? = null): Flow<LivePlaybackState?> = callbackFlow {
    val controller = awaitConnect()
    if (controller == null) {
      trySend(null)
      close()
      return@callbackFlow
    }

    fun emitSnapshot() {
      trySend(controller.livePlaybackStateSnapshot(bookId))
    }

    var tickJob: Job? = null
    fun updateTicking() {
      if (!controller.isPlaying) {
        tickJob?.cancel()
        return
      }
      if (tickJob?.isActive == true) {
        return
      }
      tickJob = launch {
        while (isActive) {
          delay(250.milliseconds)
          emitSnapshot()
        }
      }
    }

    val listener = object : Player.Listener {
      override fun onEvents(
        player: Player,
        events: Player.Events,
      ) {
        if (events.containsAny(
            Player.EVENT_IS_PLAYING_CHANGED,
            Player.EVENT_PLAY_WHEN_READY_CHANGED,
            Player.EVENT_MEDIA_ITEM_TRANSITION,
            Player.EVENT_PLAYBACK_STATE_CHANGED,
          )
        ) {
          emitSnapshot()
          updateTicking()
        }
        if (events.containsAny(
            Player.EVENT_POSITION_DISCONTINUITY,
            Player.EVENT_PLAYBACK_PARAMETERS_CHANGED,
            Player.EVENT_MEDIA_METADATA_CHANGED,
          )
        ) {
          emitSnapshot()
        }
      }
    }

    controller.addListener(listener)
    emitSnapshot()
    updateTicking()
    awaitClose {
      tickJob?.cancel()
      controller.removeListener(listener)
    }
  }

  private inline fun executeAfterPrepare(crossinline action: suspend (MediaController) -> Unit) {
    scope.launch {
      val controller = awaitConnect() ?: return@launch
      if (maybePrepare(controller)) {
        action(controller)
      }
    }
  }

  @IgnorableReturnValue
  suspend fun awaitConnect(): MediaController? {
    return try {
      connection.get().await()
    } catch (e: Exception) {
      if (e is CancellationException) currentCoroutineContext().ensureActive()
      Logger.w(e, "Error while connecting to media controller")
      null
    }
  }
}

internal suspend fun Player.skipWhenReady(
  bookId: BookId,
  forward: Boolean,
) {
  val command = if (forward) Player.COMMAND_SEEK_FORWARD else Player.COMMAND_SEEK_BACK
  fun ready() = currentBookId() == bookId && (playbackState == Player.STATE_READY || playbackState == Player.STATE_ENDED) &&
    isCommandAvailable(command)

  if (!ready()) {
    withTimeoutOrNull(5_000L) {
      callbackFlow {
        val listener = object : Player.Listener {
          override fun onEvents(
            player: Player,
            events: Player.Events,
          ) {
            trySend(Unit)
          }
        }
        addListener(listener)
        trySend(Unit)
        awaitClose { removeListener(listener) }
      }.first { ready() }
    } ?: return
  }
  if (!ready()) return
  if (forward) seekForward() else seekBack()
}

/** The book the player has loaded, which can differ from the current book until play loads that one. */
internal fun Player.currentBookId(): BookId? = when (val mediaId = currentMediaItem?.mediaId?.toMediaIdOrNull()) {
  is MediaId.Book -> mediaId.id
  is MediaId.Chapter -> mediaId.bookId
  else -> null
}
