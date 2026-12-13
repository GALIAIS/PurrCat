package com.galiais.agent.acceptance

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.ExifInterface
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.HostPluginUiSlot
import com.galiais.agent.engine.ThemeConfig
import com.galiais.agent.ui.*
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class BackdropImportAcceptanceTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val directory = File(context.cacheDir, "exports/backdrop-test-" + System.nanoTime()).apply { mkdirs() }
    private val imported = mutableListOf<String>()

    @After fun clean() {
        runBlocking { imported.forEach { ThemeBackdropStore.deleteCustom(context, it) } }
        directory.deleteRecursively()
    }

    private suspend fun load(file: File): File {
        val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
        val saved = ThemeBackdropStore.importFromUri(context, uri)
        imported += saved
        return requireNotNull(ThemeBackdropStore.resolveCustomFile(context, saved)).also { assertTrue(it.isFile) }
    }

    @Test fun floatingTabsKeepOneBackdropBelowTheStatusBar() = checkTabs(dark = true, floating = true)
    @Test fun dockedTabsKeepOneBackdropBelowTheStatusBar() = checkTabs(dark = false, floating = false)

    private fun checkTabs(dark: Boolean, floating: Boolean) {
        check(context.packageName == "com.galiais.agent.acceptance")
        check(InstrumentationRegistry.getArguments().getString("liveRuntime") != "true")
        val app = context.applicationContext as GaliaisApplication
        val source = File(directory, "stripe.png")
        // A second crop below the inset repeats the red stripe over the green area.
        val image = Bitmap.createBitmap(360, 792, Bitmap.Config.ARGB_8888)
        image.eraseColor(Color.GREEN)
        image.setPixels(IntArray(360 * 20) { Color.RED }, 0, 360, 0, 0, 360, 20)
        source.outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        image.recycle()
        val theme = ThemeConfig.DEFAULT.copy(
            backdropArt = ThemeConfig.BACKDROP_CUSTOM,
            customBackdropPath = runBlocking { load(source).name },
            backdropOpacity = 0.75f,
            navBarStyle = if (floating) "floating_glass" else "tonal_bar",
        )
        val selected = mutableIntStateOf(-1)
        val inset = if (floating) 40.dp else 28.dp
        IsolatedTestDisplay().use { display ->
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                display.activity.setContent {
                    GaliaisTheme(theme, dark = dark, reducedMotion = true) {
                        Box(Modifier.fillMaxSize().testTag("canvas").galiaisCanvasBackground()) {
                            if (selected.intValue >= 0) {
                                KeepAliveTabHost(selected.intValue, 5, Modifier.fillMaxSize()) { page ->
                                    // The secondary display has no status bar. Supply a deterministic inset.
                                    val body = Modifier.fillMaxSize().padding(top = inset, bottom = if (floating) 0.dp else 76.dp)
                                        .testTag("tab-$page")
                                    when (page) {
                                        0 -> ConversationListScreen(app, body, open = {})
                                        1 -> SshScreen(app, body, onOpenEnvironmentHub = {})
                                        2 -> FilesScreen(app, body, onUseDirectory = {}, onReferenceFile = { _, _ -> })
                                        3 -> SettingsScreen(app, body, onNavigate = {})
                                        4 -> PluginFullTabScreen(app, HostPluginUiSlot("fixture", "tab", "nav.tab", "插件"), null, body)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            compose.waitUntil(8_000) {
                compose.onAllNodesWithTag("canvas").fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
            }
            val canvas = compose.onNodeWithTag("canvas")
            val density = canvas.fetchSemanticsNode().layoutInfo.density
            val top = with(density) { inset.roundToPx() }
            val band = with(density) { 10.dp.roundToPx() }
            fun sample(): IntArray {
                val bitmap = canvas.captureToImage().asAndroidBitmap()
                return try {
                    IntArray(2 * band) { i -> bitmap.getPixel(3, if (i < band) i else top + i - band) }
                } finally { bitmap.recycle() }
            }
            compose.waitUntil(8_000) {
                val pixels = sample()
                Color.red(pixels[0]) - Color.green(pixels[0]) > 80 &&
                    Color.green(pixels[band]) - Color.red(pixels[band]) > 80
            }
            val reference = sample()
            val mismatches = mutableListOf<String>()
            for (page in listOf(1, 2, 3, 4, 0, 1)) {
                compose.runOnIdle { selected.intValue = page }
                compose.onNodeWithTag("tab-$page").assertIsDisplayed()
                val actual = sample()
                val changed = actual.indices.count { actual[it] != reference[it] }
                if (changed > 0) mismatches += "tab $page changed $changed of ${actual.size} pixels"
            }
            assertTrue(mismatches.joinToString(), mismatches.isEmpty())
        }
    }

    @Test fun contentUriAppliesJpegOrientationBeforeScaling() = runBlocking {
        val file = File(directory, "rotated.jpg")
        val source = Bitmap.createBitmap(1920, 960, Bitmap.Config.ARGB_8888)
        source.eraseColor(Color.BLUE)
        file.outputStream().use { assertTrue(source.compress(Bitmap.CompressFormat.JPEG, 95, it)) }
        source.recycle()
        ExifInterface(file.path).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
            saveAttributes()
        }
        val saved = load(file)
        assertEquals("jpg", saved.extension)
        val decoded = requireNotNull(BitmapFactory.decodeFile(saved.path))
        try {
            assertEquals(720, decoded.width)
            assertEquals(1440, decoded.height)
            assertTrue(Color.blue(decoded.getPixel(12, 12)) > 235)
        } finally {
            decoded.recycle()
        }
    }

    @Test fun transparentPngAndFailedReplacement() = runBlocking {
        val file = File(directory, "transparent.png")
        val source = Bitmap.createBitmap(64, 32, Bitmap.Config.ARGB_8888)
        source.eraseColor(0x4000ff00)
        file.outputStream().use { assertTrue(source.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        source.recycle()
        val saved = load(file)
        assertEquals("png", saved.extension)
        val decoded = requireNotNull(BitmapFactory.decodeFile(saved.path))
        try {
            assertEquals(64, decoded.width)
            assertEquals(32, decoded.height)
            assertEquals(64, Color.alpha(decoded.getPixel(0, 0)))
        } finally {
            decoded.recycle()
        }
        val previous = saved.readBytes()
        val invalid = File(directory, "invalid.jpg").apply { writeText("damaged image") }
        assertTrue(runCatching { load(invalid) }.isFailure)
        assertArrayEquals(previous, saved.readBytes())
        assertEquals(1, imported.size)
    }
}
