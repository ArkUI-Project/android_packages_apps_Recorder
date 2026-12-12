/*
 * SPDX-FileCopyrightText: 2026 The ArkUI Project
 * SPDX-License-Identifier: Apache-2.0
 */
package org.lineageos.recorder

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.speech.SpeechRecognizer
import android.view.MenuItem
import android.view.View
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.slider.Slider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.lineageos.recorder.repository.RecordingMark
import org.lineageos.recorder.repository.RecordingMetadata
import org.lineageos.recorder.ui.WaveFormView
import org.lineageos.recorder.utils.AudioDecoder
import org.lineageos.recorder.utils.OfflineTranscriber
import org.lineageos.recorder.utils.RecordIntentHelper
import java.io.File
import java.text.DateFormat
import java.util.Date
import kotlin.math.abs

class PlaybackActivity : AppCompatActivity(R.layout.activity_main) {
    private val uri by lazy { intent.data!! }
    private val wave by lazy { findViewById<WaveFormView>(R.id.recordingWaveFormView) }
    private val play by lazy { findViewById<MaterialButton>(R.id.floatingActionButton) }
    private val slider by lazy { findViewById<Slider>(R.id.playbackSlider) }
    private val timer by lazy { findViewById<TextView>(R.id.elapsedTimeTextView) }
    private val audioManager by lazy { getSystemService(AudioManager::class.java) }
    private val handler = Handler(Looper.getMainLooper())
    private var player: MediaPlayer? = null
    private var prepared = false
    private var metadata = RecordingMetadata()
    private var recordingTitle = ""
    private var speed = 1f
    private var restoredPosition = 0L
    private var transcription: Job? = null
    private var deleting = false
    private var receiverRegistered = false
    private val audioAttributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    private val focus by lazy { AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(audioAttributes).setOnAudioFocusChangeListener {
            if (it != AudioManager.AUDIOFOCUS_GAIN) pause()
        }.build() }
    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) { pause() }
    }
    private val tick = object : Runnable {
        override fun run() {
            if (prepared) {
                val position = player?.currentPosition?.toLong() ?: 0
                timer.text = WaveFormView.formatTime(position, true)
                wave.positionMs = position
                if (!slider.isPressed) slider.value = position.toFloat().coerceIn(0f, slider.valueTo)
            }
            if (prepared && player?.isPlaying == true) handler.postDelayed(this, 50)
        }
    }
    private val microphonePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) transcribe() else toast(R.string.snack_permissions_no_permission)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent.data == null) { finish(); return }
        restoredPosition = savedInstanceState?.getLong("position") ?: 0L
        speed = savedInstanceState?.getFloat("speed") ?: 1f
        WindowCompat.setDecorFitsSystemWindows(window, false)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(android.R.id.content)) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.updatePadding(left = bars.left, top = bars.top, right = bars.right, bottom = bars.bottom)
            insets
        }
        findViewById<MaterialToolbar>(R.id.studioToolbar).apply {
            setNavigationOnClickListener { finish() }
            menu.add(0, 1, 0, R.string.share).setIcon(R.drawable.ic_share)
                .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            menu.add(0, 2, 1, R.string.rename)
            menu.add(0, 3, 2, R.string.delete)
            setOnMenuItemClickListener {
                when (it.itemId) {
                    1 -> startActivity(RecordIntentHelper.getShareIntent(uri, "audio/*"))
                    2 -> rename()
                    3 -> delete()
                }; true
            }
        }
        findViewById<View>(R.id.playbackProgress).isVisible = true
        findViewById<View>(R.id.skipControls).isVisible = true
        findViewById<MaterialButton>(R.id.photoButton).apply {
            setText(R.string.studio_marks)
            setIconResource(R.drawable.ic_library_music)
            setOnClickListener { showMarks() }
        }
        findViewById<View>(R.id.markButton).setOnClickListener {
            if (prepared) {
                val time = player!!.currentPosition.toLong()
                metadata.marks.add(RecordingMark(time))
                saveMetadata()
                wave.invalidate()
                Toast.makeText(this, getString(R.string.studio_mark_added,
                    WaveFormView.formatTime(time)), Toast.LENGTH_SHORT).show()
            }
        }
        findViewById<MaterialButton>(R.id.notesButton).apply {
            setText(R.string.studio_notes)
            setOnClickListener { showNotes() }
        }
        findViewById<MaterialButton>(R.id.pauseResumeImageView).apply {
            icon = null
            text = "${speed}×"
            contentDescription = getString(R.string.studio_speed)
            setOnClickListener { chooseSpeed() }
        }
        play.isEnabled = false
        play.setOnClickListener { if (player?.isPlaying == true) pause() else startPlayback() }
        findViewById<View>(R.id.backThree).setOnClickListener { if (prepared) seek(player!!.currentPosition - 3000L) }
        findViewById<View>(R.id.forwardThree).setOnClickListener { if (prepared) seek(player!!.currentPosition + 3000L) }
        wave.onSeek = ::seek
        slider.addOnChangeListener { _, value, fromUser -> if (fromUser) seek(value.toLong()) }
        ContextCompat.registerReceiver(this, noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED)
        receiverRegistered = true
        lifecycleScope.launch {
            metadata = withContext(Dispatchers.IO) { RecordingMetadata.read(this@PlaybackActivity, uri) }
            wave.data = metadata
            loadRecording()
        }
    }

    private fun loadRecording() {
        try {
            contentResolver.query(uri, arrayOf(MediaStore.Audio.Media.DISPLAY_NAME,
                MediaStore.Audio.Media.DATE_ADDED), null, null, null)?.use {
                if (it.moveToFirst()) {
                    recordingTitle = it.getString(0)
                    findViewById<TextView>(R.id.titleTextView).text = recordingTitle.substringBeforeLast('.', recordingTitle)
                    findViewById<TextView>(R.id.subtitleTextView).text =
                        DateFormat.getDateTimeInstance().format(Date(it.getLong(1) * 1000))
                }
            }
            findViewById<TextView>(R.id.qualityTextView).setText(when {
                recordingTitle.endsWith(".wav", true) -> R.string.studio_quality_high
                recordingTitle.endsWith(".m4a", true) -> R.string.studio_quality_standard
                else -> R.string.studio_audio
            })
            val mediaPlayer = MediaPlayer()
            player = mediaPlayer
            mediaPlayer.apply {
                setAudioAttributes(audioAttributes)
                setDataSource(this@PlaybackActivity, uri)
                setOnPreparedListener {
                    prepared = true
                    metadata.durationMs = duration.coerceAtLeast(0).toLong()
                    slider.valueTo = duration.coerceAtLeast(1).toFloat()
                    findViewById<TextView>(R.id.durationTextView).text = WaveFormView.formatTime(duration.toLong())
                    play.isEnabled = true
                    seek(restoredPosition)
                    updatePlayButton()
                    decodeWaveform()
                }
                setOnCompletionListener {
                    handler.removeCallbacks(tick)
                    tick.run()
                    updatePlayButton()
                    audioManager.abandonAudioFocusRequest(focus)
                }
                setOnErrorListener { _, _, _ ->
                    prepared = false
                    handler.removeCallbacks(tick)
                    audioManager.abandonAudioFocusRequest(focus)
                    play.isEnabled = false
                    toast(R.string.studio_failed)
                    true
                }
                prepareAsync()
            }
        } catch (e: Exception) {
            player?.release()
            player = null
            toast(R.string.studio_failed)
        }
    }

    private fun startPlayback() {
        if (!prepared || audioManager.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return
        player?.let {
            if (it.currentPosition >= it.duration - 30) it.seekTo(0)
            it.playbackParams = it.playbackParams.setSpeed(speed)
            it.start()
            handler.removeCallbacks(tick)
            handler.post(tick)
        }
        updatePlayButton()
    }

    private fun pause() {
        handler.removeCallbacks(tick)
        if (prepared && player?.isPlaying == true) player?.pause()
        audioManager.abandonAudioFocusRequest(focus)
        updatePlayButton()
    }

    private fun updatePlayButton() {
        val playing = prepared && player?.isPlaying == true
        play.setText(if (playing) R.string.pause else R.string.play)
        play.setIconResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play_arrow)
    }

    private fun seek(time: Long) {
        if (!prepared) return
        val target = time.coerceIn(0, metadata.durationMs)
        player?.seekTo(target, MediaPlayer.SEEK_CLOSEST)
        wave.positionMs = target
        timer.text = WaveFormView.formatTime(target, true)
        slider.value = target.toFloat().coerceIn(0f, slider.valueTo)
    }

    private fun chooseSpeed() {
        val speeds = floatArrayOf(.5f, .75f, 1f, 1.25f, 1.5f, 2f)
        MaterialAlertDialogBuilder(this).setTitle(R.string.studio_speed)
            .setSingleChoiceItems(speeds.map { "$it×" }.toTypedArray(), speeds.indexOfFirst { it == speed }) { dialog, which ->
                speed = speeds[which]
                if (prepared && player?.isPlaying == true) player?.playbackParams = player!!.playbackParams.setSpeed(speed)
                findViewById<MaterialButton>(R.id.pauseResumeImageView).text = "$speed×"
                dialog.dismiss()
            }.show()
    }

    private fun decodeWaveform() {
        if (metadata.amplitudes.size * metadata.sampleMs >= metadata.durationMs - 200) return
        lifecycleScope.launch {
            val peaks = withContext(Dispatchers.IO) {
                val result = RecordingMetadata()
                runCatching {
                    var samplesPerBin = 4410
                    var count = 0
                    var peak = 0
                    var time = 0L
                    AudioDecoder.decode(this@PlaybackActivity, uri, onFormat = { rate, channels ->
                        samplesPerBin = (rate * channels / 10).coerceAtLeast(1)
                    }) { pcm, _ ->
                        while (pcm.remaining() >= 2) {
                            peak = maxOf(peak, abs(pcm.short.toInt()))
                            if (++count >= samplesPerBin) {
                                result.addAmplitude(time, peak)
                                time += 100
                                count = 0
                                peak = 0
                            }
                        }
                    }
                    if (count > 0) result.addAmplitude(time, peak)
                }.getOrNull()?.let { result }
            } ?: return@launch
            metadata.amplitudes.clear()
            metadata.amplitudes.addAll(peaks.amplitudes)
            metadata.sampleMs = peaks.sampleMs
            wave.invalidate()
            saveMetadata()
        }
    }

    private fun showMarks() {
        if (metadata.marks.isEmpty()) { toast(R.string.studio_no_marks); return }
        val marks = metadata.marks.sortedBy { it.timeMs }
        MaterialAlertDialogBuilder(this).setTitle(R.string.studio_marks)
            .setItems(marks.map { WaveFormView.formatTime(it.timeMs, true) +
                if (it.photo != null) " · ${getString(R.string.studio_photo)}" else "" }.toTypedArray()) { _, index ->
                val mark = marks[index]
                seek(mark.timeMs)
                mark.photo?.let { name ->
                    val file = File(filesDir, "recording_photos/${File(name).name}")
                    runCatching {
                        startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(
                            FileProvider.getUriForFile(this, "$packageName.photos", file), "image/*")
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
                    }.onFailure { toast(R.string.studio_failed) }
                }
            }.show()
    }

    private fun showNotes() {
        val edit = EditText(this).apply { setText(metadata.notes); minLines = 3; hint = getString(R.string.studio_note_hint) }
        MaterialAlertDialogBuilder(this).setTitle(R.string.studio_transcript)
            .setMessage(metadata.transcript.ifBlank {
                if (SpeechRecognizer.isOnDeviceRecognitionAvailable(this)) getString(R.string.studio_transcribe)
                else getString(R.string.studio_no_engine)
            }).setView(edit)
            .setPositiveButton(R.string.studio_save) { _, _ -> metadata.notes = edit.text.toString(); saveMetadata() }
            .setNeutralButton(R.string.studio_transcribe) { _, _ ->
                metadata.notes = edit.text.toString(); saveMetadata()
                if (SpeechRecognizer.isOnDeviceRecognitionAvailable(this))
                    microphonePermission.launch(android.Manifest.permission.RECORD_AUDIO)
                else toast(R.string.studio_no_engine)
            }.setNegativeButton(R.string.cancel, null).show()
    }

    private fun transcribe() {
        if (transcription?.isActive == true) return
        pause()
        val progress = MaterialAlertDialogBuilder(this).setMessage(R.string.studio_transcribing)
            .setNegativeButton(R.string.cancel) { _, _ -> transcription?.cancel() }.create()
        progress.setOnCancelListener { transcription?.cancel() }
        progress.show()
        transcription = lifecycleScope.launch {
            try {
                val text = OfflineTranscriber.transcribe(this@PlaybackActivity, uri)
                if (text.isBlank()) toast(R.string.studio_no_text) else {
                    metadata.transcript = text
                    saveMetadata()
                    showNotes()
                }
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) { toast(R.string.studio_transcript_failed)
            } catch (e: kotlinx.coroutines.CancellationException) { throw e
            } catch (e: Exception) { toast(R.string.studio_transcript_failed)
            } finally { progress.dismiss() }
        }
    }

    private fun saveMetadata() {
        if (!deleting) RecordingMetadata.saveAsync(this, uri, metadata)
    }

    private fun rename() {
        val edit = EditText(this).apply { setText(recordingTitle.substringBeforeLast('.', recordingTitle)); selectAll() }
        MaterialAlertDialogBuilder(this).setTitle(R.string.rename).setView(edit)
            .setPositiveButton(R.string.studio_save) { _, _ ->
                val name = edit.text.toString().trim().replace('/', '_')
                if (name.isNotEmpty()) lifecycleScope.launch {
                    val updated = name + "." + recordingTitle.substringAfterLast('.', "m4a")
                    val success = withContext(Dispatchers.IO) { runCatching {
                        contentResolver.update(uri, android.content.ContentValues().apply {
                            put(MediaStore.Audio.Media.DISPLAY_NAME, updated)
                            put(MediaStore.Audio.Media.TITLE, updated)
                        }, null, null) == 1
                    }.getOrDefault(false) }
                    if (success) { recordingTitle = updated; findViewById<TextView>(R.id.titleTextView).text = name }
                    else toast(R.string.studio_failed)
                }
            }.setNegativeButton(R.string.cancel, null).show()
    }

    private fun delete() {
        MaterialAlertDialogBuilder(this).setTitle(R.string.delete_title).setMessage(R.string.delete_recording_message)
            .setPositiveButton(R.string.delete) { _, _ ->
                pause()
                deleting = true
                lifecycleScope.launch {
                    val success = withContext(Dispatchers.IO) { runCatching {
                        check(contentResolver.delete(uri, null, null) == 1)
                        RecordingMetadata.delete(this@PlaybackActivity, uri)
                    }.isSuccess }
                    if (success) finish() else {
                        deleting = false
                        toast(R.string.studio_failed)
                    }
                }
            }.setNegativeButton(R.string.cancel, null).show()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putLong("position", if (prepared) player!!.currentPosition.toLong() else restoredPosition)
        outState.putFloat("speed", speed)
        super.onSaveInstanceState(outState)
    }
    override fun onStop() { pause(); super.onStop() }
    override fun onDestroy() {
        handler.removeCallbacks(tick)
        player?.release()
        player = null
        if (receiverRegistered) unregisterReceiver(noisy)
        super.onDestroy()
    }
    private fun toast(message: Int) { Toast.makeText(this, message, Toast.LENGTH_LONG).show() }
}
