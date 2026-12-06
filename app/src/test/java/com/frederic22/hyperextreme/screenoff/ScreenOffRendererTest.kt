package com.frederic22.hyperextreme.screenoff

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ScreenOffRendererTest {

    @Test
    fun catalogHasEightClassicAndNineExperimentalEffects() {
        assertEquals(8, ScreenOffEffect.classic().size)
        assertEquals(9, ScreenOffEffect.experimental().size)
        assertEquals(17, ScreenOffEffect.entries.size)
        assertEquals(17, ScreenOffEffect.entries.map { it.key }.distinct().size)
    }

    @Test
    fun configRoundTripAndSanitization() {
        val original = ScreenOffConfig(
            enabled = true,
            effectKey = ScreenOffEffect.THANOS.key,
            randomEffect = true,
            randomPool = setOf("crack", "crt", "vortex"),
            durationMs = 725,
            particleScale = 1.35f,
            intensity = 1.25f,
            zone = ScreenOffZone.TOP_RIGHT.index,
            haptic = true,
            respectLpm = false,
            skipWhenAliveActive = false,
            showAodClock = false,
        )
        val decoded = ScreenOffConfig.decode(original.encode())
        assertEquals(original, decoded)

        // Legacy encoded payload without `;aodclk=` defaults to true
        val legacy = ScreenOffConfig.decode("en=1;fx=crt;dur=550")
        assertTrue(legacy.showAodClock)

        val clamped = ScreenOffConfig(
            effectKey = "nonexistent",
            randomPool = setOf("bad_key"),
            durationMs = 99999,
            particleScale = 10f,
            intensity = -5f,
            zone = 99,
        ).sanitized()
        assertEquals(ScreenOffEffect.CRT.key, clamped.effectKey)
        assertEquals(ScreenOffConfig.MAX_DURATION_MS, clamped.durationMs)
        assertEquals(ScreenOffConfig.MAX_SCALE, clamped.particleScale, 0.001f)
        assertEquals(ScreenOffConfig.MIN_INTENSITY, clamped.intensity, 0.001f)
        assertEquals(ScreenOffZone.RANDOM.index, clamped.zone)
        assertTrue(clamped.randomPool.isNotEmpty())
    }

    @Test
    fun allSeventeenEffectsRenderCleanlyAndEndInBlack() {
        val src = Bitmap.createBitmap(180, 320, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(90, 140, 210))
        }
        val out = Bitmap.createBitmap(180, 320, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val cfg = ScreenOffConfig(enabled = true, durationMs = 500, particleScale = 1.0f, intensity = 1.0f)

        try {
            val steps = floatArrayOf(0f, 0.25f, 0.5f, 0.75f, 1.0f)
            for (fx in ScreenOffEffect.entries) {
                val renderer = ScreenOffRenderer(fx, cfg, seed = 42L)
                renderer.prepare(out.width, out.height, src)
                for (t in steps) {
                    renderer.draw(canvas, t)
                }
                // At t == 1.0f every effect must finish on pure black.
                assertEquals("Effect ${fx.key} center pixel should be black at t=1", Color.BLACK, out.getPixel(90, 160))
            }
        } finally {
            src.recycle()
            out.recycle()
        }
    }

    @Test
    fun randomEffectAlwaysResolvesFromPool() {
        val pool = setOf(ScreenOffEffect.CRACK.key, ScreenOffEffect.GLITCH.key, ScreenOffEffect.WAVE.key)
        val cfg = ScreenOffConfig(randomEffect = true, randomPool = pool)
        val rng = Random(12345)
        repeat(30) {
            val resolved = cfg.resolveEffect(rng)
            assertTrue(resolved.key in pool)
        }
    }

    @Test
    fun allSeventeenThumbnailsRenderNonBlankBitmaps() {
        for (fx in ScreenOffEffect.entries) {
            val bmp = ScreenOffThumbnails.getOrRender(fx)
            assertEquals(216, bmp.width)
            assertEquals(384, bmp.height)
            var nonBlack = 0
            for (y in 0 until bmp.height step 16) {
                for (x in 0 until bmp.width step 16) {
                    if (bmp.getPixel(x, y) != Color.BLACK) nonBlack++
                }
            }
            assertTrue("Thumbnail for ${fx.key} should contain visible scene pixels", nonBlack > 0)
        }
    }

    @Test
    fun particleEffectsPreserveCrispHdSourceAtStartAndConvergeToBlack() {
        val w = 180
        val h = 320
        val colorA = Color.rgb(240, 210, 40)
        val colorB = Color.rgb(25, 65, 225)
        val src = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        for (y in 0 until h) {
            for (x in 0 until w) {
                src.setPixel(x, y, if (((x / 2) + (y / 2)) % 2 == 0) colorA else colorB)
            }
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val cfg = ScreenOffConfig(
            enabled = true,
            durationMs = 550,
            particleScale = 1.0f,
            intensity = 1.0f,
            zone = ScreenOffZone.CENTER.index,
        )
        val targets = listOf(
            ScreenOffEffect.ASH,
            ScreenOffEffect.SAND,
            ScreenOffEffect.THANOS,
            ScreenOffEffect.VORTEX,
            ScreenOffEffect.PIXEL,
        )

        try {
            for (fx in targets) {
                val renderer = ScreenOffRenderer(fx, cfg, seed = 42L)
                renderer.prepare(w, h, src)

                // Frame 0 (t = 0f) must preserve fine 2px source pattern without coarse pixelation or dimming
                renderer.draw(canvas, 0f)
                var exactMatches = 0
                var sampled = 0
                for (y in 10 until h - 10 step 6) {
                    for (x in 10 until w - 10 step 6) {
                        sampled++
                        if (out.getPixel(x, y) == src.getPixel(x, y)) exactMatches++
                    }
                }
                assertEquals(
                    "Effect ${fx.key} should preserve crisp HD frame at t=0 ($exactMatches/$sampled)",
                    sampled,
                    exactMatches,
                )

                // Mid-frame renders without crash and retains visible pixels
                renderer.draw(canvas, 0.46f)
                var midNonBlack = 0
                for (y in 0 until h step 12) {
                    for (x in 0 until w step 12) {
                        if (out.getPixel(x, y) != Color.BLACK) midNonBlack++
                    }
                }
                assertTrue("Effect ${fx.key} should have visible content at mid-frame", midNonBlack > 0)

                // End frame (t = 1f) converges strictly to pure black
                renderer.draw(canvas, 1.0f)
                assertEquals("Effect ${fx.key} must end on black", Color.BLACK, out.getPixel(w / 2, h / 2))
            }
        } finally {
            src.recycle()
            out.recycle()
        }
    }

    @Test
    fun followTapMapsClampedCoordinatesAndFallsBackToFixedRandomZones() {
        // Exactly 8 effects support trigger zone
        val zoneEffects = ScreenOffEffect.entries.filter { it.supportsTriggerZone }.map { it.key }.toSet()
        assertEquals(
            setOf("crack", "pixel", "thanos", "ink", "swirl", "tiles", "vortex", "wave"),
            zoneEffects,
        )
        assertEquals(ScreenOffZone.FOLLOW_TAP, ScreenOffZone.DISPLAY_ORDER[0])
        assertEquals(ScreenOffZone.RANDOM, ScreenOffZone.DISPLAY_ORDER[1])
        assertEquals(ScreenOffZone.CENTER, ScreenOffZone.DISPLAY_ORDER[2])
        assertEquals(ScreenOffZone.entries.size, ScreenOffZone.DISPLAY_ORDER.size)

        val cfg = ScreenOffConfig(
            enabled = true,
            effectKey = ScreenOffEffect.WAVE.key,
            zone = ScreenOffZone.FOLLOW_TAP.index,
        )
        assertEquals(ScreenOffZone.FOLLOW_TAP.index, ScreenOffConfig.decode(cfg.encode()).zone)

        val src = Bitmap.createBitmap(200, 400, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(60, 120, 200))
        }
        try {
            // Exact normalized tap coordinate mapping
            val rExact = ScreenOffRenderer(
                effect = ScreenOffEffect.WAVE,
                config = cfg,
                seed = 7L,
                customOriginNormX = 0.25f,
                customOriginNormY = 0.75f,
            )
            rExact.prepare(200, 400, src)
            assertEquals(50f, rExact.resolvedOriginX, 0.01f)
            assertEquals(300f, rExact.resolvedOriginY, 0.01f)

            // Extreme edge coordinates clamp to [0.02, 0.98]
            val rClamped = ScreenOffRenderer(
                effect = ScreenOffEffect.CRACK,
                config = cfg,
                seed = 7L,
                customOriginNormX = -0.5f,
                customOriginNormY = 1.5f,
            )
            rClamped.prepare(200, 400, src)
            assertEquals(4f, rClamped.resolvedOriginX, 0.01f)
            assertEquals(392f, rClamped.resolvedOriginY, 0.01f)

            // Null or NaN custom coordinates fall back to the 7 fixed random zones
            val validFallbackOrigins = setOf(
                100f to 200f, // CENTER
                100f to 64f,  // TOP
                100f to 336f, // BOTTOM
                36f to 72f,   // TOP_LEFT
                164f to 72f,  // TOP_RIGHT
                36f to 328f,  // BOTTOM_LEFT
                164f to 328f, // BOTTOM_RIGHT
            )
            val seen = LinkedHashSet<Pair<Float, Float>>()
            for (seed in 1L..25L) {
                val rFallback = ScreenOffRenderer(
                    effect = ScreenOffEffect.WAVE,
                    config = cfg,
                    seed = seed,
                    customOriginNormX = if (seed % 2L == 0L) null else Float.NaN,
                    customOriginNormY = null,
                )
                rFallback.prepare(200, 400, src)
                val pt = rFallback.resolvedOriginX to rFallback.resolvedOriginY
                assertTrue("Fallback origin $pt must be one of the 7 fixed zones", pt in validFallbackOrigins)
                seen.add(pt)
            }
            assertTrue("Fallback should vary across multiple seeds", seen.size >= 3)
        } finally {
            src.recycle()
        }
    }
}
