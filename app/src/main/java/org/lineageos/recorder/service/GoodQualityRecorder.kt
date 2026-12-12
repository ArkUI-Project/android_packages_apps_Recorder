/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 * Modified by ArkUI to release failed sessions and stop paused recordings directly.
 */

package org.lineageos.recorder.service

import android.Manifest.permission
import android.content.Context
import android.media.MediaRecorder
import androidx.annotation.RequiresPermission
import java.io.File
import java.io.IOException

class GoodQualityRecorder(private val context: Context) : SoundRecording {
    private var recorder: MediaRecorder? = null
    private var isPaused = false

    @RequiresPermission(permission.RECORD_AUDIO)
    @Throws(IOException::class)
    override fun startRecording(file: File) {
        val input = MediaRecorder(context)
        try {
            input.setAudioSource(MediaRecorder.AudioSource.DEFAULT)
            input.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            input.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            input.setOutputFile(file)
            input.prepare()
            input.start()
            recorder = input
        } catch (e: Exception) {
            input.release()
            throw e
        }
    }

    override fun stopRecording() = recorder?.let {
        // needed to prevent app crash when starting and stopping too fast
        try {
            it.stop()
        } catch (rte: RuntimeException) {
            return false
        } finally {
            it.release()
            recorder = null
            isPaused = false
        }

        return true
    } ?: false

    override fun pauseRecording() = recorder?.let {
        if (isPaused) {
            return false
        }

        isPaused = true

        it.pause()

        true
    } ?: false

    override fun resumeRecording() = recorder?.let {
        if (!isPaused) {
            return false
        }

        it.resume()

        isPaused = false

        true
    } ?: false

    override val currentAmplitude: Int
        get() = recorder?.maxAmplitude ?: 0

    override val fileExtension = "m4a"

    override val mimeType = "audio/mp4a-latm"
}
