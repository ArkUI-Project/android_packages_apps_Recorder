/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 * Modified by ArkUI: finish WAV headers before publishing a saved recording.
 */

package org.lineageos.recorder.service

import android.Manifest.permission
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import androidx.annotation.RequiresPermission
import org.lineageos.recorder.utils.PcmConverter
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

class HighQualityRecorder : SoundRecording {
    private var record: AudioRecord? = null
    private var file: File? = null
    @Volatile private var maxAmplitude = 0
    @Volatile private var finalized = false
    @Volatile private var isRecording = false
    private var recordingThread: Thread? = null

    @RequiresPermission(permission.RECORD_AUDIO)
    override fun startRecording(file: File) {
        this.file = file

        val audioFormat = AudioFormat.Builder()
            .setSampleRate(SAMPLING_RATE)
            .setChannelMask(CHANNEL_IN)
            .setEncoding(FORMAT)
            .build()
        val input = AudioRecord(
            MediaRecorder.AudioSource.DEFAULT, audioFormat.sampleRate,
            audioFormat.channelMask, audioFormat.encoding, BUFFER_SIZE
        )
        try {
            input.startRecording()
            check(input.recordingState == AudioRecord.RECORDSTATE_RECORDING)
        } catch (e: RuntimeException) {
            input.release()
            throw e
        }
        record = input
        finalized = false
        isRecording = true

        recordingThread = Thread { recordingThreadImpl() }.also { it.start() }
    }

    override fun stopRecording(): Boolean {
        if (record == null) {
            return false
        }

        isRecording = false

        try {
            record?.stop()
            recordingThread?.join(2000)
            return recordingThread?.isAlive != true && finalized
        } finally {
            record?.release()
            record = null
            recordingThread = null
        }
    }

    override fun pauseRecording(): Boolean {
        if (!isRecording) {
            return false
        }

        record?.stop()

        return true
    }

    override fun resumeRecording(): Boolean {
        if (!isRecording) {
            return false
        }
        record?.startRecording()
        return true
    }

    override val currentAmplitude: Int
        get() {
            return maxAmplitude
        }

    private fun recordingThreadImpl() {
        try {
            FileOutputStream(file).use { out ->
                PcmConverter.writeWavHeader(out, SAMPLING_RATE, CHANNEL_IN)

                val buffer = ByteArray(BUFFER_SIZE)
                val samples = ByteBuffer.wrap(buffer).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                var hasAudio = false
                while (isRecording) {
                    val read = record?.read(buffer, 0, BUFFER_SIZE) ?: 0
                    if (read > 0) {
                        out.write(buffer, 0, read)

                        hasAudio = true
                        var peak = 0
                        for (i in 0 until read / 2) {
                            peak = maxOf(peak, abs(samples.get(i).toInt()))
                        }
                        maxAmplitude = peak
                    } else if (read == AudioRecord.ERROR_DEAD_OBJECT) {
                        throw IOException("Audio input was disconnected")
                    } else if (isRecording) {
                        Thread.sleep(20)
                    }
                }

                if (!hasAudio) return
                PcmConverter.updateWavHeader(out)
            }
            finalized = true
        } catch (e: Exception) {
            Log.e(TAG, "Cannot finalize WAV recording", e)
        }
    }

    override val fileExtension = "wav"

    override val mimeType = "audio/wav"

    companion object {
        private const val TAG = "HighQualityRecorder"

        private const val SAMPLING_RATE = 44100
        private const val CHANNEL_IN = AudioFormat.CHANNEL_IN_STEREO
        private const val FORMAT = AudioFormat.ENCODING_PCM_16BIT
        private val BUFFER_SIZE = AudioRecord.getMinBufferSize(
            SAMPLING_RATE,
            CHANNEL_IN,
            FORMAT
        )
    }
}
