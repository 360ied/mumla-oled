/*
 * Copyright (C) 2014 Andrew Comminos
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package se.lublin.mumla.util

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.text.Html
import android.util.Base64
import android.util.Log
import android.util.LruCache
import android.util.TypedValue
import kotlin.math.roundToInt

/**
 * ImageGetter for Mumble messages and MOTDs. Like upstream Mumble, only
 * `data:` images are rendered; external resources are never fetched.
 */
class MumbleImageGetter(context: Context) : Html.ImageGetter {
    private val mContext: Context = context.applicationContext

    // Keyed by a digest: the raw data URI can embed megabytes of base64.
    private val mBitmapCache = object : LruCache<String, Bitmap>(
        maxOf((Runtime.getRuntime().maxMemory() / 1024 / 8).toInt(), 1024)
    ) {
        override fun sizeOf(key: String, bitmap: Bitmap): Int = maxOf(1, bitmap.byteCount / 1024)
    }

    override fun getDrawable(source: String?): Drawable? {
        if (source == null || !source.regionMatches(0, "data:image", 0, 10, ignoreCase = true)) {
            return null
        }
        val cacheKey = digest(source)
        mBitmapCache.get(cacheKey)?.let { return createDrawable(it) }
        val commaIndex = source.indexOf(',')
        if (commaIndex == -1 || commaIndex == source.length - 1) {
            return null
        }
        val base64 = source.substring(commaIndex + 1).trim().trim('"', '\'').trim()
        val bitmap = decodeBoundedImage(
            decodeBase64Bytes(base64), CHAT_MAX_DIMENSION, CHAT_MAX_PIXELS.toLong()
        ) ?: return null
        mBitmapCache.put(cacheKey, bitmap)
        return createDrawable(bitmap)
    }

    class ImageBounds(@JvmField val width: Int, @JvmField val height: Int) {
        override fun equals(other: Any?): Boolean =
            other is ImageBounds && width == other.width && height == other.height

        override fun hashCode(): Int = 31 * width + height

        override fun toString(): String = "ImageBounds{" + width + "x" + height + "}"
    }

    private fun createDrawable(bitmap: Bitmap): Drawable? {
        val drawable = BitmapDrawable(mContext.resources, bitmap)
        val metrics = mContext.resources.displayMetrics

        val intrinsicWidth = bitmap.width
        val intrinsicHeight = bitmap.height
        val horizontalPaddingPx = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, HORIZONTAL_PADDING_DP.toFloat(), metrics
        ).toInt()

        val bounds = calculateImageBounds(
            intrinsicWidth,
            intrinsicHeight,
            metrics.widthPixels,
            metrics.heightPixels,
            horizontalPaddingPx,
            metrics.density
        ) ?: return null

        drawable.setBounds(0, 0, bounds.width, bounds.height)
        return drawable
    }

    private fun digest(source: String): String {
        val hash = java.security.MessageDigest.getInstance("SHA-256")
            .digest(source.toByteArray(Charsets.UTF_8))
        return hash.joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val TAG = "MumbleImageGetter"

        /** The maximum image size in bytes to load. */
        private const val MAX_LENGTH = 10 * 1024 * 1024

        /**
         * Receive-side decode caps for chat images. The send path already caps
         * outgoing images at 1600 px, so 4096 px / ~16 MP comfortably covers
         * interop without handing the decoder an unbounded allocation.
         */
        const val CHAT_MAX_DIMENSION = 4096
        const val CHAT_MAX_PIXELS = 16 * 1024 * 1024

        /**
         * Absolute rejection ceiling applied before the sampled decode. Anything
         * past this is a compressed bomb, never a photo: refuse outright instead
         * of downsampling.
         */
        const val ABSOLUTE_MAX_DIMENSION = 32768
        const val ABSOLUTE_MAX_PIXELS = 64L * 1024 * 1024

        /** Estimated total horizontal padding/margin around chat message text in dp. */
        private const val HORIZONTAL_PADDING_DP = 48

        /** Maximum dimension in dp for an image to be treated as an icon/emoji rather than a photo. */
        const val ICON_MAX_SIZE_DP = 96

        /**
         * Calculates the display bounds for an image so that it fits the screen width (accounting for padding)
         * while preserving aspect ratio, and capping maximum height to prevent tall images from dominating the viewport.
         * Small icons/emojis are scaled according to display density rather than stretched to the full screen width.
         */
        @JvmStatic
        fun calculateImageBounds(
            intrinsicWidth: Int,
            intrinsicHeight: Int,
            displayWidth: Int,
            displayHeight: Int,
            horizontalPaddingPx: Int
        ): ImageBounds? {
            return calculateImageBounds(
                intrinsicWidth, intrinsicHeight, displayWidth, displayHeight,
                horizontalPaddingPx, 1.0f
            )
        }

        @JvmStatic
        fun calculateImageBounds(
            intrinsicWidth: Int,
            intrinsicHeight: Int,
            displayWidth: Int,
            displayHeight: Int,
            horizontalPaddingPx: Int,
            density: Float
        ): ImageBounds? {
            if (intrinsicWidth <= 0 || intrinsicHeight <= 0 || displayWidth <= 0 || displayHeight <= 0) {
                return null
            }

            val safeDensity = if (!density.isNaN() && density.isFinite() && density > 0f) density else 1.0f
            val safePadding = maxOf(0, horizontalPaddingPx)
            val maxWidth = maxOf(displayWidth - safePadding, 1)
            val maxHeight = maxOf((displayHeight * 0.65f).toInt(), 1)

            val targetWidth: Int
            var targetHeight: Int

            val widthDp = intrinsicWidth / safeDensity
            val heightDp = intrinsicHeight / safeDensity

            if (widthDp <= ICON_MAX_SIZE_DP && heightDp <= ICON_MAX_SIZE_DP) {
                // Small icon / emoji: scale according to display density
                targetWidth = minOf(maxWidth, maxOf(1, (intrinsicWidth * safeDensity).roundToInt()))
                targetHeight = maxOf(1, (intrinsicHeight.toFloat() * targetWidth / intrinsicWidth.toFloat()).roundToInt())
            } else {
                // Photo / chat image: expand to fill chat width
                targetWidth = maxWidth
                targetHeight = maxOf(1, (intrinsicHeight.toFloat() * maxWidth / intrinsicWidth.toFloat()).roundToInt())
            }

            var finalWidth = targetWidth
            if (targetHeight > maxHeight) {
                targetHeight = maxHeight
                finalWidth = maxOf(1, (intrinsicWidth.toFloat() * maxHeight / intrinsicHeight.toFloat()).roundToInt())
            }

            return ImageBounds(finalWidth, targetHeight)
        }

        @JvmStatic
        fun percentDecode(s: String?): String? {
            if (s == null || s.indexOf('%') == -1) {
                return s
            }
            try {
                val decoded = Uri.decode(s)
                if (decoded != null) {
                    return decoded
                }
            } catch (ignored: Throwable) {
            }
            // Fallback for JVM unit tests or unmocked stubs
            val sb = StringBuilder(s.length)
            var i = 0
            while (i < s.length) {
                val c = s[i]
                if (c == '%' && i + 2 < s.length) {
                    val d1 = Character.digit(s[i + 1], 16)
                    val d2 = Character.digit(s[i + 2], 16)
                    if (d1 != -1 && d2 != -1) {
                        sb.append(((d1 shl 4) or d2).toChar())
                        i += 2
                        i++
                        continue
                    }
                }
                sb.append(c)
                i++
            }
            return sb.toString()
        }

        // No SDK_INT gate needed: minSdk 30 always has java.util.Base64
        // (API 26+; the note below is history). The catch (Throwable) blocks
        // still deliberately cover the JVM unit-test path, where
        // android.util.Base64 is stubbed out on the desktop JVM.
        @SuppressLint("NewApi")
        @JvmStatic
        fun decodeBase64Bytes(base64: String?): ByteArray? {
            if (base64 == null || base64.isEmpty()) {
                return null
            }
            val decodedBase64 = percentDecode(base64)
            var src: ByteArray?
            try {
                src = Base64.decode(decodedBase64, Base64.DEFAULT)
                if (src == null) {
                    try {
                        src = java.util.Base64.getMimeDecoder().decode(decodedBase64)
                    } catch (ignored: Throwable) {
                        return null
                    }
                }
            } catch (t: Throwable) {
                try {
                    src = java.util.Base64.getMimeDecoder().decode(decodedBase64)
                } catch (ignored: Throwable) {
                    return null
                }
            }
            if (src == null || src.isEmpty() || src.size > MAX_LENGTH) {
                return null
            }
            return src
        }

        /**
         * Pure power-of-two sampler: smallest sample size keeping both sides
         * within maxDim and total pixels within maxPixels. Invalid inputs fail
         * closed (sample size 1 lets the absolute-rejection gate decide).
         */
        @JvmStatic
        fun calculateInSampleSize(width: Int, height: Int, maxDim: Int, maxPixels: Long): Int {
            if (width <= 0 || height <= 0 || maxDim <= 0 || maxPixels <= 0) {
                return 1
            }
            var sampleSize = 1
            while (width / sampleSize > maxDim ||
                height / sampleSize > maxDim ||
                (width / sampleSize).toLong() * (height / sampleSize) > maxPixels
            ) {
                sampleSize *= 2
            }
            return sampleSize
        }

        /** True when raw dimensions exceed the absolute rejection ceiling. */
        @JvmStatic
        fun isOversize(width: Int, height: Int): Boolean {
            if (width <= 0 || height <= 0) {
                return true
            }
            return width > ABSOLUTE_MAX_DIMENSION ||
                height > ABSOLUTE_MAX_DIMENSION ||
                width.toLong() * height > ABSOLUTE_MAX_PIXELS
        }

        /**
         * Two-pass bounded decode: reads dimensions first via
         * inJustDecodeBounds, rejects bombs past the absolute ceiling, then
         * downsamples to the chat caps (4096 px / ~16 MP) before the full
         * decode. Returns null on rejection.
         */
        @JvmStatic
        fun decodeBoundedImage(data: ByteArray?, maxDim: Int, maxPixels: Long): Bitmap? {
            if (data == null || data.isEmpty() || data.size > MAX_LENGTH) {
                return null
            }
            try {
                val bounds = BitmapFactory.Options()
                bounds.inJustDecodeBounds = true
                BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
                val width = bounds.outWidth
                val height = bounds.outHeight
                if (width <= 0 || height <= 0 || isOversize(width, height)) {
                    Log.w(TAG, "rejecting oversize image: " + width + "x" + height)
                    return null
                }
                val decode = BitmapFactory.Options()
                decode.inSampleSize = calculateInSampleSize(width, height, maxDim, maxPixels)
                return BitmapFactory.decodeByteArray(data, 0, data.size, decode)
            } catch (e: OutOfMemoryError) {
                Log.w(TAG, "OOM decoding bounded image: $e")
                return null
            }
        }
    }
}
