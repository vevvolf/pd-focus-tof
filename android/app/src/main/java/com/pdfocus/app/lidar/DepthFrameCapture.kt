package com.pdfocus.app.lidar

import android.util.AtomicFile
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Little-endian TOF1 file with a timestamp and packed depth words for each frame. */
internal class DepthFrameCapture(cacheDir: File, val mode: Int, val frameCount: Int) {
    private val file = AtomicFile(File(cacheDir, FILE_NAME)).apply { delete() }
    private var framesToSkip = 3
    private var framesRecorded = 0
    private lateinit var data: ByteBuffer

    fun record(timestamp: Long, width: Int, height: Int, buffer: ByteBuffer, rowStride: Int, pixelStride: Int): Boolean {
        val pixels = buffer.slice().order(ByteOrder.LITTLE_ENDIAN)
        val limit = pixels.limit()
        if ((height - 1) * rowStride + (width - 1) * pixelStride + 2 > limit) return false
        if (framesToSkip > 0) {
            framesToSkip--
            return false
        }
        if (framesRecorded == 0) {
            data = ByteBuffer.allocate(20 + frameCount * (8 + width * height * 2)).order(ByteOrder.LITTLE_ENDIAN)
            data.put(byteArrayOf('T'.code.toByte(), 'O'.code.toByte(), 'F'.code.toByte(), '1'.code.toByte()))
            data.putInt(width).putInt(height).putInt(mode).putInt(frameCount)
        }
        data.putLong(timestamp)
        for (y in 0 until height) {
            val row = y * rowStride
            if (pixelStride == 2) {
                pixels.position(row).limit(row + width * 2)
                data.put(pixels)
                pixels.limit(limit)
            } else {
                for (x in 0 until width) data.putShort(pixels.getShort(row + x * pixelStride))
            }
        }
        framesRecorded++
        return framesRecorded == frameCount
    }

    fun save() {
        val output = file.startWrite()
        try {
            output.write(data.array())
            file.finishWrite(output)
        } catch (error: Exception) {
            file.failWrite(output)
            throw error
        }
    }

    companion object {
        const val FILE_NAME = "tof-depth16.bin"
    }
}
