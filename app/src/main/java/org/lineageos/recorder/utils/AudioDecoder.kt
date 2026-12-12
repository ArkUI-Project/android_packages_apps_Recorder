/*
 * SPDX-FileCopyrightText: 2026 The ArkUI Project
 * SPDX-License-Identifier: Apache-2.0
 */
package org.lineageos.recorder.utils

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.SystemClock
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Streams decoded PCM without retaining the recording in memory. Runs on an IO dispatcher. */
object AudioDecoder {
    suspend fun decode(context: Context, uri: Uri,
        finished: () -> Boolean = { false },
        onFormat: suspend (Int, Int) -> Unit = { _, _ -> },
        onPcm: suspend (ByteBuffer, Long) -> Unit) {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        try {
            extractor.setDataSource(context, uri, null)
            val track = (0 until extractor.trackCount).first {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            }
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            format.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            val codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            decoder = codec
            codec.configure(format, null, null, 0)
            codec.start()
            var inputDone = false
            var lastOutput = SystemClock.elapsedRealtime()
            val info = MediaCodec.BufferInfo()
            while (!finished()) {
                currentCoroutineContext().ensureActive()
                if (!inputDone) {
                    val input = codec.dequeueInputBuffer(10000)
                    if (input >= 0) {
                        val size = extractor.readSampleData(codec.getInputBuffer(input)!!, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(input, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(input, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val output = codec.dequeueOutputBuffer(info, 10000)
                if (output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val decoded = codec.outputFormat
                    check(!decoded.containsKey(MediaFormat.KEY_PCM_ENCODING) ||
                        decoded.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_16BIT)
                    onFormat(decoded.getInteger(MediaFormat.KEY_SAMPLE_RATE),
                        decoded.getInteger(MediaFormat.KEY_CHANNEL_COUNT))
                    // Waiting for recognition support is not decoder stall time.
                    lastOutput = SystemClock.elapsedRealtime()
                } else if (output >= 0) {
                    if (info.size > 0) {
                        val buffer = codec.getOutputBuffer(output)!!
                        buffer.position(info.offset)
                        buffer.limit(info.offset + info.size)
                        onPcm(buffer.slice().order(ByteOrder.LITTLE_ENDIAN), info.presentationTimeUs / 1000)
                    }
                    codec.releaseOutputBuffer(output, false)
                    lastOutput = SystemClock.elapsedRealtime()
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
                check(SystemClock.elapsedRealtime() - lastOutput < 10000) { "Audio decoder stalled" }
            }
        } finally {
            decoder?.release()
            extractor.release()
        }
    }
}
