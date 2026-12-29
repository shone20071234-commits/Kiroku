package com.kiroku.camera

import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.media.Image
import java.nio.ByteOrder
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.pow

/**
 * On-device Bayer RAW developer.
 * DNG remains the untouched archival master; the JPEG is rendered directly from the same RAW_SENSOR pixels.
 * Uses a precomputed tone LUT and inline xorshift grain so 12 MP frames develop in ~1-2 seconds.
 */
object RawDeveloper {
    data class Developed(val bitmap: Bitmap, val width: Int, val height: Int)

    private const val LUT_SIZE = 4096
    private const val LUT_MAX_INPUT = 2.0f

    // Precomputed filmic highlight shoulder + restrained toe + 2.2 gamma LUT.
    private val toneLut: FloatArray by lazy {
        FloatArray(LUT_SIZE) { i ->
            val v = (i.toFloat() / (LUT_SIZE - 1)) * LUT_MAX_INPUT
            val shoulder = if (v <= 0.72f) {
                v
            } else {
                0.72f + 0.28f * (1f - exp((-(v - 0.72f) / 0.28f).toDouble()).toFloat())
            }
            (shoulder - 0.012f).coerceAtLeast(0f).pow(1f / 2.2f).coerceIn(0f, 1f)
        }
    }

    private fun lookupTone(v: Float): Float {
        if (v <= 0f) return 0f
        if (v >= LUT_MAX_INPUT) return toneLut[LUT_SIZE - 1]
        val idx = ((v / LUT_MAX_INPUT) * (LUT_SIZE - 1)).toInt().coerceIn(0, LUT_SIZE - 1)
        return toneLut[idx]
    }

    fun develop(image: Image, chars: CameraCharacteristics, result: CaptureResult, recipe: FilmRecipe): Developed {
        require(image.format == ImageFormat.RAW_SENSOR) { "Input is not RAW_SENSOR" }
        val plane = image.planes.first()
        val data = plane.buffer.duplicate().order(ByteOrder.nativeOrder())
        data.rewind()

        val w = image.width
        val h = image.height
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride

        val blackPattern = chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
        val white = (chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 4095).toFloat()
        val cfa = chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)
            ?: CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGGB

        val gains = result.get(CaptureResult.COLOR_CORRECTION_GAINS)
        val gr = gains?.red ?: 1f
        val gg = gains?.let { (it.greenEven + it.greenOdd) / 2f } ?: 1f
        val gb = gains?.blue ?: 1f

        val matrix = result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)?.let { t ->
            FloatArray(9) { i -> t.getElement(i / 3, i % 3).toFloat() }
        } ?: floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)

        val m0 = matrix[0]; val m1 = matrix[1]; val m2 = matrix[2]
        val m3 = matrix[3]; val m4 = matrix[4]; val m5 = matrix[5]
        val m6 = matrix[6]; val m7 = matrix[7]; val m8 = matrix[8]

        // Precompute the 4 black-level offsets & inverse denominators for the 2x2 Bayer cell.
        val blacks = FloatArray(4) { idx ->
            (blackPattern?.getOffsetForIndex(idx and 1, idx ushr 1) ?: 0).toFloat()
        }
        val invRanges = FloatArray(4) { idx ->
            1f / max(1f, white - blacks[idx])
        }

        // Copy raw normalized luminance into a flat FloatArray once for much faster demosaicing.
        val linearRaw = FloatArray(w * h)
        for (y in 0 until h) {
            val rowOff = y * rowStride
            val rowIdx = y * w
            val pyShift = (y and 1) shl 1
            for (x in 0 until w) {
                val offset = rowOff + x * pixelStride
                val v = data.getShort(offset).toInt() and 0xffff
                val bIdx = pyShift or (x and 1)
                val norm = (v - blacks[bIdx]) * invRanges[bIdx]
                linearRaw[rowIdx + x] = when {
                    norm < 0f -> 0f
                    norm > 1f -> 1f
                    else -> norm
                }
            }
        }

        // Bayer color map for the 2x2 cell: 0=R, 1=G, 2=B.
        val cfaMap = when (cfa) {
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GRBG -> intArrayOf(1, 0, 2, 1)
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GBRG -> intArrayOf(1, 2, 0, 1)
            CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_BGGR -> intArrayOf(2, 1, 1, 0)
            else -> intArrayOf(0, 1, 1, 2) // RGGB
        }

        // Precompute nearest same-colour neighbor offsets for each 2x2 position & channel.
        val dxOffsets = Array(4) { cell ->
            Array(3) { ch ->
                val py = cell ushr 1
                val px = cell and 1
                var nearest = Int.MAX_VALUE
                val list = mutableListOf<Int>()
                for (dy in -1..1) {
                    for (dx in -1..1) {
                        if (dx == 0 && dy == 0) continue
                        val nCell = (((py + dy) and 1) shl 1) or ((px + dx) and 1)
                        if (cfaMap[nCell] == ch) {
                            val d = dx * dx + dy * dy
                            if (d < nearest) {
                                nearest = d
                                list.clear()
                            }
                            if (d == nearest) list.add(dx)
                        }
                    }
                }
                list.toIntArray()
            }
        }
        val dyOffsets = Array(4) { cell ->
            Array(3) { ch ->
                val py = cell ushr 1
                val px = cell and 1
                var nearest = Int.MAX_VALUE
                val list = mutableListOf<Int>()
                for (dy in -1..1) {
                    for (dx in -1..1) {
                        if (dx == 0 && dy == 0) continue
                        val nCell = (((py + dy) and 1) shl 1) or ((px + dx) and 1)
                        if (cfaMap[nCell] == ch) {
                            val d = dx * dx + dy * dy
                            if (d < nearest) {
                                nearest = d
                                list.clear()
                            }
                            if (d == nearest) list.add(dy)
                        }
                    }
                }
                list.toIntArray()
            }
        }

        val sat = recipe.saturation
        val con = recipe.contrast
        val warmth = recipe.warmth
        val greenBias = recipe.greenBias
        val grain = recipe.grain
        val useGrain = grain > 0f
        val isMono = sat == 0f
        var rngState = (result.get(CaptureResult.SENSOR_TIMESTAMP)?.toInt() ?: 0x1234567) or 1
        // A coarse, interpolated monochrome noise field creates clumped silver-halide-
        // like texture. Independent per-channel/per-pixel noise reads as digital speckle.
        val grainStep = 2
        val grainW = (w + grainStep - 1) / grainStep + 1
        val grainH = (h + grainStep - 1) / grainStep + 1
        val grainField = if (useGrain) FloatArray(grainW * grainH) { 
            rngState = rngState xor (rngState shl 13)
            rngState = rngState xor (rngState ushr 17)
            rngState = rngState xor (rngState shl 5)
            ((rngState ushr 8) and 0xFFFF) / 32767.5f - 1f
        } else FloatArray(0)

        val pixels = IntArray(w * h)
        for (y in 0 until h) {
            val rowIdx = y * w
            val pyShift = (y and 1) shl 1
            val innerY = y in 1 until (h - 1)
            for (x in 0 until w) {
                val pIdx = rowIdx + x
                val cell = pyShift or (x and 1)
                val centerVal = linearRaw[pIdx]
                val nativeCh = cfaMap[cell]

                var r: Float
                var g: Float
                var b: Float

                if (innerY && x in 1 until (w - 1)) {
                    r = if (nativeCh == 0) centerVal else {
                        val dxs = dxOffsets[cell][0]
                        val dys = dyOffsets[cell][0]
                        var sum = 0f
                        for (i in dxs.indices) sum += linearRaw[(y + dys[i]) * w + (x + dxs[i])]
                        sum / dxs.size
                    }
                    g = if (nativeCh == 1) centerVal else {
                        val dxs = dxOffsets[cell][1]
                        val dys = dyOffsets[cell][1]
                        var sum = 0f
                        for (i in dxs.indices) sum += linearRaw[(y + dys[i]) * w + (x + dxs[i])]
                        sum / dxs.size
                    }
                    b = if (nativeCh == 2) centerVal else {
                        val dxs = dxOffsets[cell][2]
                        val dys = dyOffsets[cell][2]
                        var sum = 0f
                        for (i in dxs.indices) sum += linearRaw[(y + dys[i]) * w + (x + dxs[i])]
                        sum / dxs.size
                    }
                } else {
                    fun borderSample(ch: Int): Float {
                        if (nativeCh == ch) return centerVal
                        val dxs = dxOffsets[cell][ch]
                        val dys = dyOffsets[cell][ch]
                        var sum = 0f
                        var count = 0
                        for (i in dxs.indices) {
                            val xx = x + dxs[i]
                            val yy = y + dys[i]
                            if (xx in 0 until w && yy in 0 until h) {
                                sum += linearRaw[yy * w + xx]
                                count++
                            }
                        }
                        return if (count > 0) sum / count else centerVal
                    }
                    r = borderSample(0)
                    g = borderSample(1)
                    b = borderSample(2)
                }

                // White balance gains
                r *= gr
                g *= gg
                b *= gb

                // Camera color correction matrix
                val rr = m0 * r + m1 * g + m2 * b
                val gg2 = m3 * r + m4 * g + m5 * b
                val bb = m6 * r + m7 * g + m8 * b

                // LUT tone curve (highlight shoulder + restrained toe + gamma)
                r = lookupTone(rr)
                g = lookupTone(gg2)
                b = lookupTone(bb)

                // Saturation / Monochrome
                val luma = 0.2126f * r + 0.7152f * g + 0.0722f * b
                if (isMono) {
                    r = luma; g = luma; b = luma
                } else {
                    r = luma + (r - luma) * sat
                    g = luma + (g - luma) * sat
                    b = luma + (b - luma) * sat
                }

                // Contrast + warmth / green bias
                r = ((r - 0.5f) * con + 0.5f + warmth).coerceIn(0f, 1f)
                g = ((g - 0.5f) * con + 0.5f + greenBias).coerceIn(0f, 1f)
                b = ((b - 0.5f) * con + 0.5f - warmth).coerceIn(0f, 1f)

                // Fast inline xorshift grain (avoids Random.nextFloat overhead on 12 MP)
                if (useGrain) {
                    // Luminance-dependent monochrome grain: restrained in deep shadows/highlights,
                    // strongest through the mid-tones, unlike uniform digital RGB speckle.
                    val gx = x / grainStep
                    val gy = y / grainStep
                    val fx = (x % grainStep) / grainStep.toFloat()
                    val fy = (y % grainStep) / grainStep.toFloat()
                    val a = grainField[gy * grainW + gx]
                    val bb0 = grainField[gy * grainW + gx + 1]
                    val cc0 = grainField[(gy + 1) * grainW + gx]
                    val d = grainField[(gy + 1) * grainW + gx + 1]
                    val top = a + (bb0 - a) * fx
                    val bottom = cc0 + (d - cc0) * fx
                    val coarse = top + (bottom - top) * fy
                    // Add fine monochrome grain on top of the softly clustered field.
                    // A single luminance perturbation is shared by RGB to avoid coloured digital speckle.
                    rngState = rngState xor (rngState shl 13)
                    rngState = rngState xor (rngState ushr 17)
                    rngState = rngState xor (rngState shl 5)
                    val fine = ((rngState ushr 8) and 0xFFFF) / 32767.5f - 1f
                    val random = coarse * 0.35f + fine * 0.65f
                    val midtoneWeight = (luma * (1f - luma) * 4f).coerceIn(0f, 1f)
                    val n = random * grain * (0.18f + 0.82f * midtoneWeight)
                    r = (r + n).coerceIn(0f, 1f)
                    g = (g + n).coerceIn(0f, 1f)
                    b = (b + n).coerceIn(0f, 1f)
                }

                val ri = (r * 255f).toInt().coerceIn(0, 255)
                val gi = (g * 255f).toInt().coerceIn(0, 255)
                val bi = (b * 255f).toInt().coerceIn(0, 255)
                pixels[pIdx] = (0xFF shl 24) or (ri shl 16) or (gi shl 8) or bi
            }
        }

        // Halation: isolate only the brightest highlights, downsample the mask,
        // apply a broad separable Gaussian blur, then composite a restrained warm glow.
        // This produces a soft halo rather than the harsh 3x3 pixel outline of v0.4.
        if (recipe.halation > 0f && w > 8 && h > 8) {
            val step = 4
            val gw = (w + step - 1) / step
            val gh = (h + step - 1) / step
            val mask = FloatArray(gw * gh)
            for (gy in 0 until gh) for (gx in 0 until gw) {
                var sum = 0f
                var count = 0
                val yEnd = minOf(h, (gy + 1) * step)
                val xEnd = minOf(w, (gx + 1) * step)
                for (yy in gy * step until yEnd) for (xx in gx * step until xEnd) {
                    val color = pixels[yy * w + xx]
                    val rr = ((color ushr 16) and 255) / 255f
                    val gg0 = ((color ushr 8) and 255) / 255f
                    val bb0 = (color and 255) / 255f
                    val lum = 0.2126f * rr + 0.7152f * gg0 + 0.0722f * bb0
                    sum += ((lum - 0.70f) / 0.30f).coerceIn(0f, 1f)
                    count++
                }
                mask[gy * gw + gx] = if (count == 0) 0f else sum / count
            }
            val kernel = floatArrayOf(0.016f, 0.054f, 0.122f, 0.194f, 0.228f, 0.194f, 0.122f, 0.054f, 0.016f)
            val horizontal = FloatArray(mask.size)
            val blurred = FloatArray(mask.size)
            for (y in 0 until gh) for (x in 0 until gw) {
                var value = 0f
                for (k in -4..4) value += mask[y * gw + (x + k).coerceIn(0, gw - 1)] * kernel[k + 4]
                horizontal[y * gw + x] = value
            }
            for (y in 0 until gh) for (x in 0 until gw) {
                var value = 0f
                for (k in -4..4) value += horizontal[(y + k).coerceIn(0, gh - 1) * gw + x] * kernel[k + 4]
                blurred[y * gw + x] = value
            }
            val strength = recipe.halation.coerceIn(0f, 0.36f)
            for (y in 0 until h) for (x in 0 until w) {
                val gx = (x / step).coerceAtMost(gw - 1)
                val gy = (y / step).coerceAtMost(gh - 1)
                val gx1 = (gx + 1).coerceAtMost(gw - 1)
                val gy1 = (gy + 1).coerceAtMost(gh - 1)
                val fx = (x % step) / step.toFloat()
                val fy = (y % step) / step.toFloat()
                val top = blurred[gy * gw + gx] * (1f - fx) + blurred[gy * gw + gx1] * fx
                val bottom = blurred[gy1 * gw + gx] * (1f - fx) + blurred[gy1 * gw + gx1] * fx
                val glow = (top * (1f - fy) + bottom * fy) * strength
                if (glow > 0.001f) {
                    val idx = y * w + x
                    val color = pixels[idx]
                    val add = (glow * 255f).toInt().coerceAtMost(48)
                    val rr = (((color ushr 16) and 255) + add).coerceAtMost(255)
                    val gg0 = (((color ushr 8) and 255) + (add * 0.42f).toInt()).coerceAtMost(255)
                    val bb0 = ((color and 255) + (add * 0.10f).toInt()).coerceAtMost(255)
                    pixels[idx] = (0xFF shl 24) or (rr shl 16) or (gg0 shl 8) or bb0
                }
            }
        }

        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bitmap.setPixels(pixels, 0, w, 0, 0, w, h)
        return Developed(bitmap, w, h)
    }
}
