package app.hermesandroid.settings

import android.app.Application
import android.content.res.Configuration
import app.hermesandroid.R
import java.util.Locale
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
class VoiceCopyTest {
    @Test fun dictationHelpDoesNotExposeHostImplementationInAnySupportedLanguage() {
        val app = RuntimeEnvironment.getApplication()
        for (locale in listOf("en", "es", "it")) {
            val config = Configuration(app.resources.configuration).apply { setLocale(Locale.forLanguageTag(locale)) }
            val ctx = app.createConfigurationContext(config)
            val internalId = "private_backend_command"
            val help = ctx.getString(R.string.voicepage_engine_hermes_help).format(internalId)
            assertFalse("Provider disclosed in $locale: $help", internalId in help)
            org.junit.Assert.assertEquals("Remove the old provider row in $locale", 0,
                ctx.resources.getIdentifier("voicepage_transcription", "string", ctx.packageName))
        }
    }
}
