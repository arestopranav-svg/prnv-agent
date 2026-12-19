package com.prnv.agent.art

import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.View.MeasureSpec
import android.widget.ImageView
import androidx.core.view.allViews
import androidx.test.platform.app.InstrumentationRegistry
import com.prnv.agent.AccessGuide
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Locale

class GalaxyGuideTest {
    @Test fun onlyTheHelpVideoCanReplaceJoy() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            for (profile in AccessGuide.entries.filter { it != AccessGuide.ANDROID }) {
                val page = SetupView(instrumentation.targetContext, true, {}, {}, {})
                fun hasJoy() = page.allViews.any { it is SkyView || it.javaClass == ImageView::class.java }
                fun help(retry: Boolean) = page.showAccessHelp(retry, {}, {}, profile)
                assertTrue(hasJoy())
                help(false)
                assertFalse(hasJoy())
                assertEquals(1, page.allViews.count { it is GalaxyGuideView })
                help(true)
                assertTrue(hasJoy())
                assertFalse(page.allViews.any { it is GalaxyGuideView })
            }
        }
    }

    @Test fun installedBadgeAndTouchMarkerShareTheRowCenter() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        instrumentation.runOnMainSync {
            val config = Configuration(app.resources.configuration).apply {
                densityDpi = 480
                uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or Configuration.UI_MODE_NIGHT_NO
            }
            val host = app.createConfigurationContext(config)
            for (sdk in 33..37) {
                val guide = AccessGuide.select("samsung", "samsung", sdk)
                val view = GalaxyGuideView(host, guide)
                view.layout(0, 0, 1080, 828)
                val image = Bitmap.createBitmap(1080, 828, Bitmap.Config.ARGB_8888)
                view.drawFrame(Canvas(image), 2.55f)
                val x = listOf(102, 108, 126, 126, 126)[sdk - 33]
                val y = if (sdk == 37) 402 else 404
                val tint = when (sdk) {
                    33 -> 0xffe27281.toInt()
                    34 -> 0xff1e79f9.toInt()
                    else -> 0xff397aff.toInt()
                }
                // Outer badge, white inset, arrow stem and the line underneath it.
                for (dx in listOf(-34, 34)) assertEquals(tint, image.getPixel(x + dx, y))
                assertEquals(Color.WHITE, image.getPixel(x + 13, y - 9))
                assertEquals(tint, image.getPixel(x, y - 9))
                assertEquals(tint, image.getPixel(x, y + 13))
                val pulse = (y - 48..y + 48).filter {
                    val pixel = image.getPixel(960, it)
                    Color.blue(pixel) - Color.red(pixel) > 65
                }
                assertTrue(pulse.isNotEmpty())
                assertEquals(y.toDouble(), (pulse.first() + pulse.last() + 1) / 2.0, 1.0)
                save(image, "sdk-$sdk")
            }
        }
    }

    @Test fun compactEnglishGuideFitsWithKoreanDeviceLocale() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        instrumentation.runOnMainSync {
            val config = Configuration(app.resources.configuration).apply {
                setLocale(Locale.KOREA)
                fontScale = 1.3f
                uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or Configuration.UI_MODE_NIGHT_YES
            }
            val host = app.createConfigurationContext(config)
            val page = SetupView(host, true, {}, {}, {})
            for (step in 1..2) {
                page.showAccessHelp(step == 2, {}, {}, AccessGuide.GALAXY_RECENT)
                page.measure(MeasureSpec.makeMeasureSpec(host.dp(320), MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
                page.layout(0, 0, page.measuredWidth, page.measuredHeight)
                val image = Bitmap.createBitmap(page.width, page.height, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(image)
                canvas.drawColor(Color.BLACK)
                page.draw(canvas)
                val last = page.getChildAt(page.childCount - 1)
                assertFalse(last.bottom > page.height || last.right > page.width)
                save(image, "compact-$step")
            }
        }
    }

    @Test fun eachStepRendersADifferentTarget() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        instrumentation.runOnMainSync {
            for (mode in listOf(Configuration.UI_MODE_NIGHT_YES, Configuration.UI_MODE_NIGHT_NO)) {
                val english = mutableListOf<Bitmap>()
                for (locale in listOf(Locale.US, Locale.KOREA)) {
                    val config = Configuration(app.resources.configuration).apply {
                        setLocale(locale)
                        uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or mode
                    }
                    val view = GalaxyGuideView(app.createConfigurationContext(config), AccessGuide.GALAXY_RECENT)
                    view.layout(0, 0, 680, 520)
                    val frames = mutableListOf<Bitmap>()
                    for (step in 0..4) {
                        val image = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                        view.drawFrame(Canvas(image), step + .55f)
                        if (step == 1) {
                            // App info and the gap following it stay visible under the popup.
                            fun title(frame: Bitmap) = Bitmap.createBitmap(frame, 90, 6, 166, 80)
                            assertTrue("Menu covered the title", title(image).sameAs(title(frames[0])))
                        }
                        assertFalse(frames.any { it.sameAs(image) })
                        frames.add(image)
                        if (locale == Locale.US) english.add(image)
                        else assertTrue("Locale changed step $step", english[step].sameAs(image))
                        val theme = if (mode == Configuration.UI_MODE_NIGHT_YES) "dark" else "light"
                        save(image, "${locale.language}-$theme-$step")
                    }
                }
            }
        }
    }

    private fun save(image: Bitmap, name: String) {
        if (InstrumentationRegistry.getArguments().getString("saveGuide") != "true") return
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        File(app.cacheDir, "english-guide-$name.png").outputStream().use {
            image.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }
}
