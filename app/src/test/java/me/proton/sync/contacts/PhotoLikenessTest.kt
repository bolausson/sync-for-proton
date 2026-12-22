package me.proton.sync.contacts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sin

/** B-125: the phone's smaller copy of Proton's photo is told from another picture. */
class PhotoLikenessTest {

    /** A made-up picture at [width] by [height]: waves of colour, a dark disc and a bright bar, each pixel the mean of 4 by 4 points. */
    private fun picture(width: Int, height: Int, shift: Double = 0.0, light: Int = 0, noise: Int = 0, disc: Double = 0.2): PhotoLikeness.Cells {
        val random = java.util.Random(7)
        fun at(u: Double, v: Double): IntArray {
            val inDisc = (u - 0.4) * (u - 0.4) + (v - 0.5) * (v - 0.5) < disc * disc
            val inBar = u > 0.8 && v > 0.3
            return when {
                inDisc -> intArrayOf(40, 30, 60)
                inBar -> intArrayOf(240, 230, 90)
                else -> intArrayOf((128 + 90 * sin(6 * u + 2 * v)).toInt(), (128 + 90 * sin(5 * v)).toInt(), (128 + 60 * sin(9 * u * v)).toInt())
            }
        }
        val pixels = IntArray(width * height) { i ->
            val sum = IntArray(3)
            for (a in 0..3) for (b in 0..3) {
                val c = at((i % width + (a + 0.5) / 4) / width + shift, (i / width + (b + 0.5) / 4) / height)
                for (k in 0..2) sum[k] += c[k]
            }
            fun channel(k: Int) = (sum[k] / 16 + light + if (noise > 0) random.nextInt(2 * noise + 1) - noise else 0).coerceIn(0, 255)
            (0xFF shl 24) or (channel(0) shl 16) or (channel(1) shl 8) or channel(2)
        }
        return PhotoLikeness.cells(pixels, width, height)!!
    }

    @Test
    fun `a smaller copy, encoded anew, is the same picture`() {
        val original = picture(400, 300)
        for ((w, h) in listOf(400 to 300, 200 to 150, 173 to 130, 129 to 97, 96 to 72)) {
            assertTrue("$w x $h", PhotoLikeness.alike(picture(w, h, noise = 8), original))
            assertTrue("$w x $h", PhotoLikeness.alike(original, picture(w, h, noise = 8)))
        }
        assertTrue(PhotoLikeness.alike(picture(96, 145), picture(300, 453)))
    }

    @Test
    fun `a larger one is a better one the user set, no copy`() {
        // Proton web stores a photo at 180 pixels: the same picture set in full size on the phone goes up (review of B-125).
        assertTrue(PhotoLikeness.isCopy(picture(96, 72, noise = 8), picture(180, 135)))
        assertTrue(PhotoLikeness.isCopy(picture(180, 135, noise = 8), picture(180, 135)))
        assertFalse(PhotoLikeness.isCopy(picture(400, 300), picture(180, 135)))
        assertFalse(PhotoLikeness.isCopy(picture(96, 96), picture(180, 135)))
    }

    @Test
    fun `a tall picture cut to whole pixels is the same, one cropped by a little is not`() {
        for ((w, h) in listOf(1170 to 2532, 1284 to 2778, 1080 to 2400, 3000 to 4000, 4032 to 1960)) {
            val scale = 720.0 / maxOf(w, h)
            fun of(width: Int, height: Int) = PhotoLikeness.Cells(width, height, IntArray(768))
            assertTrue("$w x $h", PhotoLikeness.isCopy(of((w * scale).toInt(), (h * scale).toInt()), of(w, h)))
            assertFalse("$w x $h, 4 percent off", PhotoLikeness.isCopy(of((w * scale).toInt(), (h * scale * 0.96).toInt()), of(w, h)))
        }
    }

    @Test
    fun `another picture, and one the user changed, is not`() {
        val original = picture(400, 300)
        for ((what, other) in mapOf(
            "cropped to a square" to picture(300, 300), "moved within its frame" to picture(400, 300, shift = 0.05), "made brighter" to picture(400, 300, light = 8),
            "another face" to picture(400, 300, disc = 0.27), "turned" to picture(300, 400),
        )) assertFalse(what, PhotoLikeness.alike(other, original))
    }

    @Test
    fun `transparent parts count as white, and a picture smaller than the grid as none`() {
        assertEquals(setOf(255), PhotoLikeness.cells(IntArray(400), 20, 20)!!.values.toSet())
        assertEquals(setOf(0), PhotoLikeness.cells(IntArray(400) { 0xFF shl 24 }, 20, 20)!!.values.toSet())
        assertNull(PhotoLikeness.cells(IntArray(150), 15, 10))
    }
}
