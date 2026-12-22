package id.tracive.sdk.extended.ui

import android.content.Context
import android.content.res.Configuration
import androidx.test.core.app.ApplicationProvider
import id.tracive.sdk.extended.ReportErrorCode
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReportErrorTextTest {

  private fun errorIn(language: String, code: ReportErrorCode): String {
    val app = ApplicationProvider.getApplicationContext<Context>()
    val config =
      Configuration(app.resources.configuration).apply {
        setLocale(Locale.forLanguageTag(language))
      }
    return app.createConfigurationContext(config).getString(errorText(code))
  }

  // Terms of Service §5.3.2 and §7.3.2: a partner app learns only that the account cannot report
  // now, never the reason or the end date.
  @Test
  fun aBlockedReporterReadsTheAgreedTextInBothLanguages() {
    assertEquals(
      "Your Tracive account can\u2019t submit reports right now. Open the Tracive app for details.",
      errorIn("en", ReportErrorCode.REPORTER_BLOCKED),
    )
    assertEquals(
      "Akun Tracive Anda belum bisa mengirim laporan. Buka aplikasi Tracive untuk detailnya.",
      errorIn("id", ReportErrorCode.REPORTER_BLOCKED),
    )
  }
}
