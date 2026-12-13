package suwayomi.tachidesk.launcher

import com.github.weisj.darklaf.LafManager
import com.github.weisj.darklaf.theme.Theme
import com.github.weisj.darklaf.theme.spec.AccentColorRule
import com.github.weisj.darklaf.theme.spec.ColorToneRule
import com.github.weisj.darklaf.theme.spec.ContrastRule
import com.github.weisj.darklaf.theme.spec.FontSizeRule
import com.github.weisj.darklaf.theme.spec.PreferredThemeStyle
import io.github.config4k.registerCustomType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import suwayomi.tachidesk.launcher.config.ConfigManager
import suwayomi.tachidesk.launcher.config.DownloadConversionType
import suwayomi.tachidesk.launcher.config.DurationType
import suwayomi.tachidesk.launcher.config.MutableStateFlowType
import suwayomi.tachidesk.launcher.config.ServerConfig
import suwayomi.tachidesk.launcher.settings.LauncherSettings.WebUIFlavor
import java.awt.Color
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class I18nTest {
    @Test
    fun `every supported locale loads all base keys cleanly`() {
        val base = I18n.loadProperties("en")
        val baseKeys = base.stringPropertyNames()
        assertEquals(159, baseKeys.size, "Expected 159 base i18n keys")

        for (locale in I18n.supportedLocales) {
            val props = I18n.loadProperties(locale)
            val missing = baseKeys.filter { props.getProperty(it).isNullOrBlank() }
            assertTrue(
                missing.isEmpty(),
                "Locale '$locale' missing/blank keys: ${missing.joinToString(", ")}",
            )
            assertFalse(
                props.getProperty("app.title").contains('\uFFFD'),
                "Locale '$locale' contains replacement char",
            )
        }
    }

    @Test
    fun `os locale resolution maps aliases and regional tags cleanly`() {
        assertEquals("tr", I18n.resolveLocaleCode(null, Locale.forLanguageTag("tr-TR")))
        assertEquals("zh-Hans", I18n.resolveLocaleCode(null, Locale.forLanguageTag("zh-CN")))
        assertEquals("zh-Hant", I18n.resolveLocaleCode(null, Locale.forLanguageTag("zh-TW")))
        assertEquals("pt-BR", I18n.resolveLocaleCode(null, Locale.forLanguageTag("pt-BR")))
        assertEquals("pt", I18n.resolveLocaleCode(null, Locale.forLanguageTag("pt-PT")))
        assertEquals("he", I18n.resolveLocaleCode(null, Locale.forLanguageTag("iw-IL")))
        assertEquals("nb", I18n.resolveLocaleCode(null, Locale.forLanguageTag("no-NO")))
        assertEquals("fil", I18n.resolveLocaleCode(null, Locale.forLanguageTag("tl-PH")))
        assertEquals("en", I18n.resolveLocaleCode(null, Locale.forLanguageTag("xx-ZZ")))
        assertEquals("ja", I18n.resolveLocaleCode("ja", Locale.forLanguageTag("tr-TR")))
    }

    @Test
    fun `syncBundledWebUI installs and updates webUI without touching user data`() {
        val tempRoot = Files.createTempDirectory("bs-webui-sync-test")
        try {
            val bundled = tempRoot.resolve("bundled")
            Files.createDirectories(bundled.resolve("assets"))
            bundled.resolve("index.html").writeText("<html>v1</html>")
            bundled.resolve("revision").writeText("r3617")
            bundled.resolve("assets/app.js").writeText("console.log(1)")

            val dataDir = tempRoot.resolve("data")
            Files.createDirectories(dataDir)
            val dbMarker = dataDir.resolve("database.mv.db")
            dbMarker.writeText("user-db")

            LauncherViewModel.syncBundledWebUI(dataDir.toString(), bundled)
            assertEquals("<html>v1</html>", dataDir.resolve("webUI/index.html").readText())
            assertEquals("r3617", dataDir.resolve("webUI/revision").readText())
            assertEquals("user-db", dbMarker.readText())
            assertFalse(dataDir.resolve("webUI.new").exists())

            dataDir.resolve("webUI/index.html").writeText("<html>keep</html>")
            LauncherViewModel.syncBundledWebUI(dataDir.toString(), bundled)
            assertEquals("<html>keep</html>", dataDir.resolve("webUI/index.html").readText())

            bundled.resolve("revision").writeText("r3618")
            bundled.resolve("index.html").writeText("<html>v2</html>")
            LauncherViewModel.syncBundledWebUI(dataDir.toString(), bundled)
            assertEquals("r3618", dataDir.resolve("webUI/revision").readText())
            assertEquals("<html>v2</html>", dataDir.resolve("webUI/index.html").readText())
            assertEquals("user-db", dbMarker.readText())
        } finally {
            tempRoot.toFile().deleteRecursively()
        }
    }

    @Test
    fun `server defaults load port 24567 and CUSTOM webUIFlavor from built server jar`() {
        registerCustomType(MutableStateFlowType())
        registerCustomType(DurationType())
        registerCustomType(DownloadConversionType())

        val buildDir = Path.of("..").resolve("server").resolve("build").normalize()
        val serverJar =
            Files.list(buildDir).use { stream ->
                stream
                    .filter { it.fileName.toString().endsWith(".jar") && !it.fileName.toString().contains("plain") }
                    .findFirst()
                    .orElseThrow { AssertionError("No server shadowJar found in $buildDir") }
            }
        val dataDir = Files.createTempDirectory("bs-config-defaults-test")
        try {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val cfg = ServerConfig(scope, ConfigManager(serverJar, dataDir.toString()))
            assertEquals(24567, cfg.port.value)
            assertEquals(WebUIFlavor.Custom, cfg.webUIFlavor.value)
        } finally {
            dataDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `darklaf resolves ember orange dark theme`() {
        val ember = Color(0xFF, 0x7A, 0x1A)
        val selection = Color(0xCC, 0x5E, 0x10)
        val theme =
            LafManager.themeForPreferredStyle(
                PreferredThemeStyle(
                    ContrastRule.STANDARD,
                    ColorToneRule.DARK,
                    AccentColorRule.fromColor(ember, selection),
                    FontSizeRule.getDefault(),
                ),
            )
        assertTrue(Theme.isDark(theme))
        assertEquals(ember, theme.accentColorRule.accentColor)
        assertEquals(selection, theme.accentColorRule.selectionColor)
    }
}
