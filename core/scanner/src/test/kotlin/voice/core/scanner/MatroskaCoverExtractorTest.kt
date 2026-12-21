package voice.core.scanner

import android.content.Context
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.kotest.matchers.file.shouldBeAFile
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import voice.core.documentfile.CachedDocumentFileFactory
import voice.core.logging.api.LogWriter
import voice.core.logging.api.Logger
import voice.core.scanner.matroska.MatroskaCoverExtractor
import java.io.File

@RunWith(AndroidJUnit4::class)
class MatroskaCoverExtractorTest {

  @get:Rule
  val temporaryFolder = TemporaryFolder()

  @Test
  fun mka() {
    val coverExtractor = MatroskaCoverExtractor(ApplicationProvider.getApplicationContext())
    val testFile = File(javaClass.classLoader!!.getResource("mka_with_cover.mka")!!.toURI())
    val coverFile = temporaryFolder.newFile("cover.jpg")
    val extracted = coverExtractor.extract(
      input = testFile.toUri(),
      outputFile = coverFile,
    )
    extracted shouldBe true
    coverFile.shouldBeAFile()
  }

  @Test
  fun `a file that can't be read has no answer, not no cover`() {
    val coverExtractor = MatroskaCoverExtractor(ApplicationProvider.getApplicationContext())
    val missing = File(temporaryFolder.root, "missing.mka")

    coverExtractor.extract(input = missing.toUri(), outputFile = temporaryFolder.newFile("cover.jpg")) shouldBe null
  }

  @Test
  fun `a jpg attachment with generic MIME still supplies cover art`() {
    val source = requireNotNull(javaClass.classLoader!!.getResource("mka_with_cover.mka")).readBytes()
    val offset = source.toString(Charsets.ISO_8859_1).indexOf("image/jpeg")
    check(offset >= 0)
    "binary/bin".toByteArray().copyInto(source, offset)
    val input = temporaryFolder.newFile("generic.mka").apply { writeBytes(source) }
    val cover = temporaryFolder.newFile("out.jpg")
    MatroskaCoverExtractor(ApplicationProvider.getApplicationContext()).extract(input.toUri(), cover) shouldBe true
    cover.readBytes().take(3) shouldBe listOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte())
  }

  @Test
  fun `a numeric document ID uses the provider name to detect Matroska`() = runTest {
    val input = "content://example/document/104".toUri()
    val output = temporaryFolder.newFile("cover.jpg")
    val documents = mockk<CachedDocumentFileFactory> {
      every { create(input) } returns mockk { every { name } returns "Book.mka" }
    }
    val matroska = mockk<MatroskaCoverExtractor> {
      every { extract(input, output) } returns true
    }
    val context = ApplicationProvider.getApplicationContext<Context>()
    CoverExtractor(context, documents, matroska).extractCover(input, output) shouldBe true
  }

  companion object {

    @BeforeClass
    @JvmStatic
    fun setup() {
      Logger.install(
        object : LogWriter {
          override fun log(
            severity: Logger.Severity,
            message: String,
            throwable: Throwable?,
          ) {
            println(
              buildString {
                append("${severity.name}: ")
                append(message)
                if (throwable != null) {
                  append(", $throwable")
                }
              },
            )
          }
        },
      )
    }
  }
}
