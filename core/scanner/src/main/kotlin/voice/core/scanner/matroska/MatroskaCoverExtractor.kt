package voice.core.scanner.matroska

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import dev.zacsweers.metro.Inject
import org.ebml.EBMLReader
import org.ebml.Element
import org.ebml.matroska.MatroskaDocTypes
import voice.core.logging.api.Logger
import java.io.File

@Inject
internal class MatroskaCoverExtractor(private val context: Context) {

  init {
    // force static initialization of MatroskaDocTypes
    MatroskaDocTypes.Void.level
  }

  private data class AttachmentInfo(
    val filename: String?,
    val data: ByteArray,
    val priority: Int,
  )

  /** Whether [input] has a cover attached, written to [outputFile]; null if the file can't be read or parsed. */
  fun extract(
    input: Uri,
    outputFile: File,
  ): Boolean? {
    return try {
      SafSeekableDataSource(context.contentResolver, input).use { dataSource ->
        val reader = EBMLReader(dataSource)

        validateHeader(dataSource, reader)

        val segment = reader.readNextElement()
        if (!(segment isType MatroskaDocTypes.Segment)) {
          throw MatroskaParseException("Expected Segment element")
        }

        var best: AttachmentInfo? = null

        segment.forEachChild(dataSource, reader) { child ->
          if (child.isType(MatroskaDocTypes.Attachments)) {
            Logger.d("Found Attachments segment")
            child.forEachChild(dataSource, reader) { attachmentChild ->
              if (attachmentChild.isType(MatroskaDocTypes.AttachedFile)) {
                val attachment = processAttachment(dataSource, reader, attachmentChild)
                if (attachment != null && attachment.priority > (best?.priority ?: Int.MIN_VALUE)) {
                  best = attachment
                }
              }
            }
          }
        }

        val bestCover = best
        if (bestCover != null) {
          outputFile.writeBytes(bestCover.data)
          Logger.d("Extracted cover: ${bestCover.filename} (priority: ${bestCover.priority})")
          return true
        }

        Logger.d("No cover art found in Matroska attachments")
        false
      }
    } catch (e: RuntimeException) {
      // jebml throws undeclared exceptions, so we need to wrap them
      // An open failure (offline storage, dropped permission) looks the same as a parse error here, so neither
      // counts as having no cover: that would be remembered, and the file never read again.
      Logger.e(e, "Error extracting cover from Matroska file: $input")
      return null
    }
  }

  private fun processAttachment(
    dataSource: SafSeekableDataSource,
    reader: EBMLReader,
    attachedFile: Element,
  ): AttachmentInfo? {
    var filename: String? = null
    var description: String? = null
    var data: ByteArray? = null

    attachedFile.forEachChild(dataSource, reader) { child ->
      when {
        child.isType(MatroskaDocTypes.FileName.type) -> {
          filename = child.readString(dataSource)
          Logger.d("Found filename: $filename")
        }
        child.isType(MatroskaDocTypes.FileDescription.type) -> {
          description = child.readString(dataSource)
          Logger.d("Found description: $description")
        }
        child.isType(MatroskaDocTypes.FileData) -> {
          child.readData(dataSource)
          data = child.dataArray
          Logger.d("Found file data: ${data?.size} bytes")
        }
      }
    }

    return if (data != null && isImageAttachment(data)) {
      val priority = calculatePriority(filename = filename, description = description)
      AttachmentInfo(filename = filename, data = data, priority = priority)
    } else {
      null
    }
  }

  // Some muxers attach artwork as generic binary data. Inspect the header without allocating a bitmap.
  private fun isImageAttachment(data: ByteArray): Boolean {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
    return bounds.outWidth > 0 && bounds.outHeight > 0
  }

  private fun calculatePriority(
    filename: String?,
    description: String?,
  ): Int {
    val elements = setOfNotNull(filename, description)
    fun containsElement(element: String): Boolean {
      return elements.any { it.contains(element, ignoreCase = true) }
    }
    return when {
      containsElement("front") -> 10
      containsElement("cover") -> 9
      containsElement("folder") -> 8
      containsElement("album") -> 8
      containsElement("artwork") -> 6
      containsElement("thumb") -> 6
      filename != null -> 2
      else -> 1
    }
  }
}
