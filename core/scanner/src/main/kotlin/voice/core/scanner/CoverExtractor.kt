package voice.core.scanner

import android.content.Context
import android.net.Uri
import androidx.media3.common.FileTypes
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.extractor.metadata.flac.PictureFrame
import androidx.media3.extractor.metadata.id3.ApicFrame
import androidx.media3.inspector.MetadataRetriever
import dev.zacsweers.metro.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.withTimeout
import voice.core.documentfile.CachedDocumentFileFactory
import voice.core.logging.api.Logger
import voice.core.scanner.matroska.MatroskaCoverExtractor
import java.io.File
import kotlin.time.Duration.Companion.minutes

internal fun Uri.extension(): String = lastPathSegment.orEmpty().substringAfterLast('/').substringAfterLast('.', "").lowercase()

@Inject
internal class CoverExtractor(
  private val context: Context,
  private val documentFileFactory: CachedDocumentFileFactory,
  private val matroskaCoverExtractor: MatroskaCoverExtractor,
) {

  /** Writes the embedded cover of [input] to [outputFile]. Returns whether it has one, or null if it can't be read now. */
  suspend fun extractCover(
    input: Uri,
    outputFile: File,
  ): Boolean? {
    val fileType = FileTypes.inferFileTypeFromUri(input)
    // A storage provider can use a numeric document ID even when the display name ends in .mka.
    val name = if (fileType == FileTypes.UNKNOWN && input.scheme == "content" && input.extension().isEmpty()) {
      documentFileFactory.create(input).name
    } else {
      null
    }
    val extension = name?.substringAfterLast('.', "")?.lowercase() ?: input.extension()
    if (fileType == FileTypes.MATROSKA || extension == "mka" || extension == "mkv") {
      return matroskaCoverExtractor.extract(input, outputFile)
    }

    val trackGroups = retrieveMetadata(input)
      ?: return null

    repeat(trackGroups.length) { trackGroupIndex ->
      val trackGroup = trackGroups[trackGroupIndex]
      repeat(trackGroup.length) { formatIndex ->
        val format = trackGroup.getFormat(formatIndex)
        val metadata = format.metadata
        if (metadata != null) {
          repeat(metadata.length()) { metadataIndex ->
            when (val entry = metadata.get(metadataIndex)) {
              is ApicFrame -> {
                Logger.w("Found image frame in ${trackGroup.type}")
                outputFile.outputStream().use { output ->
                  output.write(entry.pictureData)
                }
                return true
              }
              is PictureFrame -> {
                Logger.w("Found image frame in ${trackGroup.type}")
                outputFile.outputStream().use { output ->
                  output.write(entry.pictureData)
                }
                return true
              }
              else -> {
                Logger.v("Unknown metadata entry: $entry")
              }
            }
          }
        }
      }
    }
    return false
  }

  private suspend fun retrieveMetadata(uri: Uri): TrackGroupArray? {
    return try {
      MetadataRetriever.Builder(context, MediaItem.fromUri(uri))
        .build()
        // a file the storage app never delivers, like a stalled cloud download, would hold up the scan for good
        .use { withTimeout(1.minutes) { it.retrieveTrackGroups().await() } }
    } catch (e: Exception) {
      if (e is CancellationException) currentCoroutineContext().ensureActive()
      Logger.w(e, "Error retrieving metadata")
      null
    }
  }
}
