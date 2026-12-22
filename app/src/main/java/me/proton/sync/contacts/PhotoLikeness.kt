package me.proton.sync.contacts

import android.graphics.BitmapFactory
import ezvcard.property.Photo
import kotlin.math.abs

/**
 * Whether two photos are one picture, one of them a smaller, newly encoded copy (2.2.11, B-125). A version before 2.2.10 wrote no
 * record of which of Proton's photos the phone's row shows (ShownFields), so the first edit of such a contact after the update
 * sent the phone's copy, at most 720 pixels on most phones, in place of Proton's photo. The pictures themselves tell: the
 * contacts provider scales a photo and encodes it again, but cuts nothing off. Strict, as the answer "the same" keeps Proton's
 * photo and leaves out the phone's: one the user cropped, turned, or changed in light or colour is another, and so is any
 * that cannot be read.
 */
internal object PhotoLikeness {

    /** A picture as [SIDE] by [SIDE] averages of its red, green and blue, transparent parts as on white, and its size. */
    class Cells(val width: Int, val height: Int, val values: IntArray)

    /** Whether the phone's [mine] shows Proton's [proton]. */
    fun samePicture(mine: Photo, proton: Photo): Boolean = try {
        val (a, b) = cellsOf(mine) to cellsOf(proton)
        a != null && b != null && isCopy(a, b)
    } catch (e: Exception) {
        false
    } catch (e: OutOfMemoryError) {
        false
    }

    private fun cellsOf(photo: Photo): Cells? {
        val image = ContactsMapper.imageOf(photo) ?: return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(image, 0, image.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (minOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= DECODED) sample *= 2
        val bitmap = BitmapFactory.decodeByteArray(image, 0, image.size, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        return cells(pixels, bitmap.width, bitmap.height, bounds.outWidth, bounds.outHeight).also { bitmap.recycle() }
    }

    /**
     * The [Cells] of [pixels] (ARGB, row by row, [width] by [height]) of a picture of [fullWidth] by [fullHeight]. A pixel on
     * the border of two cells counts for both by its share, so that pictures of other sizes give the same. Null for one smaller than the grid.
     */
    fun cells(pixels: IntArray, width: Int, height: Int, fullWidth: Int = width, fullHeight: Int = height): Cells? {
        if (width < SIDE || height < SIDE) return null
        val sums = DoubleArray(SIDE * SIDE * 3)
        for (y in 0 until height) for ((row, high) in shares(y, height)) for (x in 0 until width) {
            val pixel = pixels[y * width + x]
            val alpha = pixel ushr 24
            for ((column, wide) in shares(x, width)) for (channel in 0..2) {
                val color = (pixel shr (16 - 8 * channel)) and 0xFF
                sums[(row * SIDE + column) * 3 + channel] += high * wide * (color * alpha + 255 * (255 - alpha)) / 255.0
            }
        }
        // The shares of one cell add up to a cell's size in pixels.
        val size = (width.toDouble() / SIDE) * (height.toDouble() / SIDE)
        return Cells(fullWidth, fullHeight, IntArray(sums.size) { Math.round(sums[it] / size).toInt() })
    }

    /** The cells pixel [at] of [of] lies in, each with the part of the pixel in it. */
    private fun shares(at: Int, of: Int): List<Pair<Int, Double>> {
        val from = at.toDouble() * SIDE / of
        val to = (at + 1).toDouble() * SIDE / of
        val first = from.toInt()
        val perCell = of.toDouble() / SIDE
        return if (to <= first + 1 || first + 1 >= SIDE) listOf(first to 1.0)
        else listOf(first to (first + 1 - from) * perCell, first + 1 to (to - first - 1) * perCell)
    }

    /** Whether [mine] is a copy of [proton]: the same picture and no larger. A larger one is a better one the user set. */
    fun isCopy(mine: Cells, proton: Cells): Boolean = mine.width <= proton.width + 1 && mine.height <= proton.height + 1 && alike(mine, proton)

    /** Whether [a] and [b] have one shape, to a pixel of the smaller, and differ nowhere by more than encoding and scaling make. */
    fun alike(a: Cells, b: Cells): Boolean {
        val (small, large) = if (a.width <= b.width) a to b else b to a
        // Each side of the smaller is cut to a whole pixel; of a tall picture one in the width is more in the height.
        if (abs(small.height - large.height.toDouble() * small.width / large.width) > 1 + maxOf(1.0, large.height.toDouble() / large.width)) return false
        val apart = a.values.indices.map { abs(a.values[it] - b.values[it]) }
        return apart.max() <= MOST_APART && apart.average() <= MEAN_APART
    }

    private const val SIDE = 16

    /** The least pixels of the shorter side a picture is decoded at, where it has them. */
    private const val DECODED = 128

    private const val MOST_APART = 16
    private const val MEAN_APART = 3.0
}
