package com.rasedpro.astro

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.location.Location
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object AstroStorageHelper {

    data class SavedFile(
        val success: Boolean,
        val uriString: String,
        val displayPath: String,
        val bytesWritten: Long = 0L,
        val error: String? = null
    )

    private fun sanitizeSegment(input: String, fallback: String): String {
        val cleaned = input.replace(Regex("[^a-zA-Z0-9._-]"), "_").trim('_', '.')
        return cleaned.ifEmpty { fallback }
    }

    fun saveStreamToMediaStore(
        context: Context,
        filename: String,
        mimeType: String,
        subfolder: String,
        preferDownloads: Boolean = false,
        writer: (OutputStream) -> Unit
    ): SavedFile {
        val safeName = sanitizeSegment(filename, "rased_${System.currentTimeMillis()}.bin")
        val safeSub = sanitizeSegment(subfolder, "LIGHT")
        val baseDirName = "RasedProV5"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val attempts = mutableListOf<Triple<Uri, String, String>>()
            if (preferDownloads) {
                attempts.add(
                    Triple(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        "${Environment.DIRECTORY_DOWNLOADS}/$baseDirName/$safeSub",
                        mimeType
                    )
                )
            } else {
                attempts.add(
                    Triple(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                        "${Environment.DIRECTORY_PICTURES}/$baseDirName/$safeSub",
                        mimeType
                    )
                )
                // Fallback for OEM ROMs that reject image/x-adobe-dng or image/tiff in Images table
                attempts.add(
                    Triple(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        "${Environment.DIRECTORY_DOWNLOADS}/$baseDirName/$safeSub",
                        if (mimeType.startsWith("image/")) "application/octet-stream" else mimeType
                    )
                )
            }

            var lastErr: String? = null
            for ((collection, relPath, effectiveMime) in attempts) {
                var insertedUri: Uri? = null
                try {
                    val values = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, safeName)
                        put(MediaStore.MediaColumns.MIME_TYPE, effectiveMime)
                        put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
                        put(MediaStore.MediaColumns.IS_PENDING, 1)
                    }
                    insertedUri = resolver.insert(collection, values)
                        ?: throw IllegalStateException("MediaStore insert returned null for $relPath")

                    val counting = CountingOutputStream(
                        resolver.openOutputStream(insertedUri)
                            ?: throw IllegalStateException("Unable to open output stream for $insertedUri")
                    )
                    counting.use { out ->
                        writer(out)
                        out.flush()
                    }

                    val publish = ContentValues().apply {
                        put(MediaStore.MediaColumns.IS_PENDING, 0)
                    }
                    resolver.update(insertedUri, publish, null, null)

                    return SavedFile(
                        success = true,
                        uriString = insertedUri.toString(),
                        displayPath = "$relPath/$safeName",
                        bytesWritten = counting.count
                    )
                } catch (t: Throwable) {
                    lastErr = t.message ?: t::class.java.simpleName
                    if (insertedUri != null) {
                        try {
                            resolver.delete(insertedUri, null, null)
                        } catch (_: Throwable) {
                        }
                    }
                }
            }
            return SavedFile(
                success = false,
                uriString = "",
                displayPath = "",
                error = lastErr ?: "MediaStore save failed"
            )
        } else {
            return try {
                val rootType = if (preferDownloads) Environment.DIRECTORY_DOWNLOADS else Environment.DIRECTORY_PICTURES
                @Suppress("DEPRECATION")
                val root = Environment.getExternalStoragePublicDirectory(rootType)
                val dir = File(root, "$baseDirName/$safeSub")
                if (!dir.exists() && !dir.mkdirs()) {
                    throw IllegalStateException("Cannot create folder ${dir.absolutePath}")
                }
                val file = File(dir, safeName)
                val counting = CountingOutputStream(FileOutputStream(file))
                counting.use { out ->
                    writer(out)
                    out.flush()
                }
                MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), arrayOf(mimeType), null)
                SavedFile(
                    success = true,
                    uriString = Uri.fromFile(file).toString(),
                    displayPath = file.absolutePath,
                    bytesWritten = counting.count
                )
            } catch (t: Throwable) {
                SavedFile(
                    success = false,
                    uriString = "",
                    displayPath = "",
                    error = t.message ?: t::class.java.simpleName
                )
            }
        }
    }

    /**
     * Streams a valid little-endian uncompressed 24-bit RGB TIFF row-by-row
     * to avoid allocating a full width*height*3 array in memory.
     */
    fun writeTiff24FromBitmap(bitmap: Bitmap, out: OutputStream) {
        val w = bitmap.width
        val h = bitmap.height
        val pixelBytes = w.toLong() * h.toLong() * 3L
        require(pixelBytes <= 0xFFFFFF00L) { "TIFF image exceeds 4 GB classic TIFF limit" }

        val numEntries = 11
        val ifdOffset = 8
        val ifdSize = 2 + numEntries * 12 + 4
        val bpsOffset = ifdOffset + ifdSize
        val pixelOffset = bpsOffset + 6

        val header = ByteBuffer.allocate(pixelOffset).order(ByteOrder.LITTLE_ENDIAN)
        // Little-endian marker "II"
        header.put(0x49.toByte())
        header.put(0x49.toByte())
        header.putShort(42.toShort())
        header.putInt(ifdOffset)

        header.putShort(numEntries.toShort())
        fun addTag(tag: Int, type: Int, count: Int, value: Int) {
            header.putShort(tag.toShort())
            header.putShort(type.toShort())
            header.putInt(count)
            if (type == 3 && count == 1) {
                header.putShort(value.toShort())
                header.putShort(0)
            } else {
                header.putInt(value)
            }
        }

        addTag(256, 4, 1, w)                  // ImageWidth
        addTag(257, 4, 1, h)                  // ImageLength
        addTag(258, 3, 3, bpsOffset)          // BitsPerSample (8,8,8)
        addTag(259, 3, 1, 1)                  // Compression = None
        addTag(262, 3, 1, 2)                  // PhotometricInterpretation = RGB
        addTag(273, 4, 1, pixelOffset)        // StripOffsets
        addTag(277, 3, 1, 3)                  // SamplesPerPixel = 3
        addTag(278, 4, 1, h)                  // RowsPerStrip
        addTag(279, 4, 1, pixelBytes.toInt()) // StripByteCounts
        addTag(284, 3, 1, 1)                  // PlanarConfiguration = Chunky
        addTag(296, 3, 1, 1)                  // ResolutionUnit = None
        header.putInt(0)                      // Next IFD = 0

        header.putShort(8)
        header.putShort(8)
        header.putShort(8)
        out.write(header.array())

        val rowPixels = IntArray(w)
        val rowRgb = ByteArray(w * 3)
        for (y in 0 until h) {
            bitmap.getPixels(rowPixels, 0, w, 0, y, w, 1)
            var p = 0
            for (x in 0 until w) {
                val c = rowPixels[x]
                rowRgb[p++] = ((c shr 16) and 0xFF).toByte()
                rowRgb[p++] = ((c shr 8) and 0xFF).toByte()
                rowRgb[p++] = (c and 0xFF).toByte()
            }
            out.write(rowRgb)
        }
    }

    /**
     * Streams a valid little-endian Baseline TIFF 6.0 uncompressed 48-bit (16-bit per channel)
     * linear RGB TIFF row-by-row with multi-row strips, XResolution/YResolution, Orientation,
     * and SampleFormat tags in strict ascending order for full Sequator / DSS / Siril compatibility.
     */
    fun writeTiff48FromRgb16(
        rArr: IntArray,
        gArr: IntArray,
        bArr: IntArray,
        width: Int,
        height: Int,
        scaleFactor: Double,
        out: OutputStream
    ) {
        val pixelBytes = width.toLong() * height.toLong() * 6L
        require(pixelBytes <= 0xFFFFFF00L) { "TIFF image exceeds 4 GB classic TIFF limit" }

        val rowsPerStrip = 64
        val numStrips = (height + rowsPerStrip - 1) / rowsPerStrip
        val numEntries = 15
        val ifdOffset = 8
        val ifdSize = 2 + numEntries * 12 + 4
        val bpsOffset = ifdOffset + ifdSize
        val sfOffset = bpsOffset + 6
        val xResOffset = sfOffset + 6
        val yResOffset = xResOffset + 8
        val stripOffsetsPos = yResOffset + 8
        val stripCountsPos = stripOffsetsPos + numStrips * 4
        val pixelOffset = stripCountsPos + numStrips * 4

        val stripOffsets = IntArray(numStrips)
        val stripCounts = IntArray(numStrips)
        var curOffset = pixelOffset
        for (s in 0 until numStrips) {
            val rows = minOf(rowsPerStrip, height - s * rowsPerStrip)
            val byteCount = rows * width * 6
            stripOffsets[s] = curOffset
            stripCounts[s] = byteCount
            curOffset += byteCount
        }

        val header = ByteBuffer.allocate(pixelOffset).order(ByteOrder.LITTLE_ENDIAN)
        header.put(0x49.toByte())
        header.put(0x49.toByte())
        header.putShort(42.toShort())
        header.putInt(ifdOffset)
        header.putShort(numEntries.toShort())

        fun addTag(tag: Int, type: Int, count: Int, value: Int) {
            header.putShort(tag.toShort())
            header.putShort(type.toShort())
            header.putInt(count)
            if (type == 3 && count == 1) {
                header.putShort(value.toShort())
                header.putShort(0)
            } else {
                header.putInt(value)
            }
        }

        // Strict ascending tag ID order (Baseline TIFF 6.0 RGB + SampleFormat)
        addTag(256, 4, 1, width)                 // ImageWidth
        addTag(257, 4, 1, height)                // ImageLength
        addTag(258, 3, 3, bpsOffset)             // BitsPerSample (16,16,16)
        addTag(259, 3, 1, 1)                     // Compression = None
        addTag(262, 3, 1, 2)                     // PhotometricInterpretation = RGB
        addTag(273, 4, numStrips, stripOffsetsPos) // StripOffsets
        addTag(274, 3, 1, 1)                     // Orientation = TopLeft
        addTag(277, 3, 1, 3)                     // SamplesPerPixel = 3
        addTag(278, 4, 1, rowsPerStrip)          // RowsPerStrip = 64
        addTag(279, 4, numStrips, stripCountsPos) // StripByteCounts
        addTag(282, 5, 1, xResOffset)            // XResolution = 72/1
        addTag(283, 5, 1, yResOffset)            // YResolution = 72/1
        addTag(284, 3, 1, 1)                     // PlanarConfiguration = Chunky
        addTag(296, 3, 1, 2)                     // ResolutionUnit = inch
        addTag(339, 3, 3, sfOffset)              // SampleFormat = (1,1,1) unsigned int
        header.putInt(0)                         // Next IFD = 0

        header.putShort(16); header.putShort(16); header.putShort(16)
        header.putShort(1); header.putShort(1); header.putShort(1)
        header.putInt(72); header.putInt(1)
        header.putInt(72); header.putInt(1)
        for (v in stripOffsets) header.putInt(v)
        for (v in stripCounts) header.putInt(v)
        out.write(header.array())

        val rowBytes = ByteArray(width * 6)
        val rowBuf = ByteBuffer.wrap(rowBytes).order(ByteOrder.LITTLE_ENDIAN)
        for (y in 0 until height) {
            rowBuf.clear()
            val rowOff = y * width
            for (x in 0 until width) {
                val idx = rowOff + x
                val rv = (rArr[idx] * scaleFactor).toInt().coerceIn(0, 65535)
                val gv = (gArr[idx] * scaleFactor).toInt().coerceIn(0, 65535)
                val bv = (bArr[idx] * scaleFactor).toInt().coerceIn(0, 65535)
                rowBuf.putShort(rv.toShort())
                rowBuf.putShort(gv.toShort())
                rowBuf.putShort(bv.toShort())
            }
            out.write(rowBytes)
        }
    }

    fun applyRgbGainsRowByRow(source: Bitmap, rGain: Float, gGain: Float, bGain: Float): Bitmap {
        val w = source.width
        val h = source.height
        val target = if (source.isMutable && source.config == Bitmap.Config.ARGB_8888) {
            source
        } else {
            source.copy(Bitmap.Config.ARGB_8888, true)
        }
        val row = IntArray(w)
        for (y in 0 until h) {
            target.getPixels(row, 0, w, 0, y, w, 1)
            for (x in 0 until w) {
                val c = row[x]
                val a = (c ushr 24) and 0xFF
                val r = (((c shr 16) and 0xFF) * rGain).toInt().coerceIn(0, 255)
                val g = (((c shr 8) and 0xFF) * gGain).toInt().coerceIn(0, 255)
                val b = ((c and 0xFF) * bGain).toInt().coerceIn(0, 255)
                row[x] = (a shl 24) or (r shl 16) or (g shl 8) or b
            }
            target.setPixels(row, 0, w, 0, y, w, 1)
        }
        return target
    }

    fun attachJpegExif(
        context: Context,
        jpegBytes: ByteArray,
        exposureSec: Double,
        iso: Int,
        focalLengthMm: Float,
        comment: String,
        location: Location?
    ): ByteArray {
        val tmp = File.createTempFile("rased_exif_", ".jpg", context.cacheDir)
        return try {
            tmp.writeBytes(jpegBytes)
            val exif = ExifInterface(tmp.absolutePath)
            val stamp = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date())
            exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, stamp)
            exif.setAttribute(ExifInterface.TAG_MAKE, Build.MANUFACTURER)
            exif.setAttribute(ExifInterface.TAG_MODEL, Build.MODEL)
            exif.setAttribute(ExifInterface.TAG_SOFTWARE, "Rased Pro V12 Redmi Camera2")
            exif.setAttribute(ExifInterface.TAG_EXPOSURE_TIME, String.format(Locale.US, "%.6f", exposureSec))
            exif.setAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, iso.toString())
            if (focalLengthMm > 0f) {
                val num = (focalLengthMm * 100f).toInt()
                exif.setAttribute(ExifInterface.TAG_FOCAL_LENGTH, "$num/100")
            }
            exif.setAttribute(ExifInterface.TAG_USER_COMMENT, comment)
            if (location != null) {
                exif.setGpsInfo(location)
            }
            exif.saveAttributes()
            tmp.readBytes()
        } catch (_: Throwable) {
            jpegBytes
        } finally {
            tmp.delete()
        }
    }

    fun createTempCameraFile(context: Context): File {
        val dir = File(context.cacheDir, "camera").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        return File(dir, "NATIVE_$stamp.jpg")
    }

    private class CountingOutputStream(private val delegate: OutputStream) : OutputStream() {
        var count: Long = 0L
            private set

        override fun write(b: Int) {
            delegate.write(b)
            count++
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            delegate.write(b, off, len)
            count += len
        }

        override fun flush() {
            delegate.flush()
        }

        override fun close() {
            delegate.close()
        }
    }
}
