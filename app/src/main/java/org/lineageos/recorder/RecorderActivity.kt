/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 * Modified by ArkUI: expressive timeline, session annotations and internal playback.
 */

package org.lineageos.recorder

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.graphics.drawable.AnimatedVectorDrawable
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.provider.MediaStore
import android.telephony.TelephonyManager
import android.view.View
import android.widget.TextView
import android.widget.EditText
import android.widget.Toast
import android.net.Uri
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import com.google.android.material.button.MaterialButton
import com.google.android.material.appbar.MaterialToolbar
import org.lineageos.recorder.repository.RecordingMetadata
import java.io.File
import java.util.UUID
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.launch
import org.lineageos.recorder.models.UiStatus
import org.lineageos.recorder.service.SoundRecorderService
import org.lineageos.recorder.ui.WaveFormView
import org.lineageos.recorder.utils.LocationHelper
import org.lineageos.recorder.utils.PermissionManager
import org.lineageos.recorder.utils.PreferencesManager
import org.lineageos.recorder.utils.Utils
import org.lineageos.recorder.viewmodels.RecordingsViewModel
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.reflect.safeCast

class RecorderActivity : AppCompatActivity(R.layout.activity_main) {
    // View models
    private val model: RecordingsViewModel by viewModels()

    // Views
    private val contentView by lazy { findViewById<View>(android.R.id.content) }
    private val elapsedTimeText by lazy { findViewById<TextView>(R.id.elapsedTimeTextView) }
    private val floatingActionButton by lazy { findViewById<MaterialButton>(R.id.floatingActionButton) }
    private val pauseResumeImageView by lazy { findViewById<MaterialButton>(R.id.pauseResumeImageView) }
    private val recordingWaveFormView by lazy { findViewById<WaveFormView>(R.id.recordingWaveFormView) }
    private val toolbar by lazy { findViewById<MaterialToolbar>(R.id.studioToolbar) }
    private val titleTextView by lazy { findViewById<TextView>(R.id.titleTextView) }

    private val locationHelper by lazy { LocationHelper(this) }
    private val permissionManager by lazy { PermissionManager(this) }
    private val preferencesManager by lazy { PreferencesManager(this) }

    private var returnAudio = false

    private var uiStatus = UiStatus.READY
    private var metadata = RecordingMetadata()
    private var elapsedMs = 0L
    private var photoName: String? = null
    private var photoTime = 0L
    private var autoStart = false
    private val choosePhoto = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            val time = photoTime
            lifecycleScope.launch {
                val extension = android.webkit.MimeTypeMap.getSingleton()
                    .getExtensionFromMimeType(contentResolver.getType(uri)) ?: "jpg"
                val name = "${UUID.randomUUID()}.$extension"
                val file = File(filesDir, "recording_photos/$name")
                val saved = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    runCatching {
                        file.parentFile!!.mkdirs()
                        contentResolver.openInputStream(uri)!!.use { input ->
                            file.outputStream().use { input.copyTo(it) }
                        }
                    }.isSuccess
                }
                if (saved) startService(Intent(this@RecorderActivity, SoundRecorderService::class.java)
                    .setAction(SoundRecorderService.ACTION_MARK)
                    .putExtra(SoundRecorderService.EXTRA_TIME, time)
                    .putExtra(SoundRecorderService.EXTRA_PHOTO, name))
                else { file.delete(); Toast.makeText(this@RecorderActivity, R.string.studio_failed, Toast.LENGTH_LONG).show() }
            }
        }
    }
    private val takePhoto = registerForActivityResult(ActivityResultContracts.TakePicture()) { saved ->
        photoName?.let { name ->
            if (saved) startService(Intent(this, SoundRecorderService::class.java)
                .setAction(SoundRecorderService.ACTION_MARK)
                .putExtra(SoundRecorderService.EXTRA_TIME, photoTime)
                .putExtra(SoundRecorderService.EXTRA_PHOTO, name))
            else File(filesDir, "recording_photos/$name").delete()
        }
        photoName = null
    }

    private val telephonyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (TelephonyManager.ACTION_PHONE_STATE_CHANGED == intent.action) {
                val state = intent.getStringExtra(TelephonyManager.EXTRA_STATE)
                if (TelephonyManager.EXTRA_STATE_OFFHOOK == state) {
                    if (uiStatus == UiStatus.RECORDING) togglePause()
                }
            }
        }
    }

    private val messenger = Messenger(object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            when (msg.what) {
                SoundRecorderService.MSG_UI_STATUS -> setStatus(msg.obj as UiStatus)
                SoundRecorderService.MSG_SOUND_AMPLITUDE -> setVisualizerAmplitude(msg.obj as Int)
                SoundRecorderService.MSG_TIME_ELAPSED -> setElapsedTime(msg.obj as Long)
                SoundRecorderService.MSG_SESSION -> {
                    metadata = RecordingMetadata.parse(msg.obj as String)
                    recordingWaveFormView.data = metadata
                }
                SoundRecorderService.MSG_SAVED -> {
                    preferencesManager.lastItemUri = Uri.parse(msg.obj as String)
                    if (returnAudio) promptUser() else {
                        startActivity(Intent(this@RecorderActivity, PlaybackActivity::class.java)
                            .setData(preferencesManager.lastItemUri))
                        finish()
                    }
                }
                SoundRecorderService.MSG_FAILED -> Toast.makeText(this@RecorderActivity,
                    R.string.studio_failed, Toast.LENGTH_LONG).show()
                else -> super.handleMessage(msg)
            }
        }
    })

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            val messengerService = Messenger(service)
            this@RecorderActivity.service = messengerService
            try {
                val msg = Message.obtain(
                    null,
                    SoundRecorderService.MSG_REGISTER_CLIENT
                )
                msg.replyTo = messenger
                messengerService.send(msg)
            } catch (e: RemoteException) {
                // In this case the service has crashed before we could even
                // do anything with it; we can count on soon being
                // disconnected (and then reconnected if it can be restarted)
                // so there is no need to do anything here.
            }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            service = null
        }
    }
    private var service: Messenger? = null
    private var isServiceBound = false

    public override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Keep the original launcher component so existing home-screen shortcuts survive.
        if (intent.action == Intent.ACTION_MAIN) {
            startActivity(Intent(this, ListActivity::class.java))
            finish()
            return
        }

        // Setup edge-to-edge
        WindowCompat.setDecorFitsSystemWindows(window, false)

        floatingActionButton.setOnClickListener { toggleSoundRecorder() }
        pauseResumeImageView.setOnClickListener { togglePause() }
        toolbar.setNavigationOnClickListener { finish() }
        toolbar.menu.add(R.string.settings_title).setIcon(R.drawable.ic_settings)
            .setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_ALWAYS)
        toolbar.setOnMenuItemClickListener { openSettings(); true }
        findViewById<View>(R.id.markButton).setOnClickListener {
            startService(Intent(this, SoundRecorderService::class.java).setAction(SoundRecorderService.ACTION_MARK))
            Toast.makeText(this, getString(R.string.studio_mark_added,
                WaveFormView.formatTime(elapsedMs)), Toast.LENGTH_SHORT).show()
        }
        findViewById<View>(R.id.photoButton).setOnClickListener {
            photoTime = elapsedMs
            val cameras = runCatching { getSystemService(android.hardware.camera2.CameraManager::class.java).cameraIdList }.getOrNull()
            if (cameras.isNullOrEmpty()) {
                Toast.makeText(this, R.string.studio_camera_unavailable, Toast.LENGTH_LONG).show()
                choosePhoto.launch("image/*")
            } else MaterialAlertDialogBuilder(this).setTitle(R.string.studio_photo)
                .setItems(arrayOf(getString(R.string.studio_photo), getString(R.string.studio_choose_photo))) { _, index ->
                    if (index == 0) capturePhoto() else choosePhoto.launch("image/*")
                }.show()
        }
        findViewById<View>(R.id.notesButton).setOnClickListener { editNotes() }
        photoName = savedInstanceState?.getString("photoName")
        photoTime = savedInstanceState?.getLong("photoTime") ?: 0
        autoStart = savedInstanceState == null && intent.getBooleanExtra("auto_start", false)
        applyUiStatus(UiStatus.READY)

        ViewCompat.setOnApplyWindowInsetsListener(contentView) { _, windowInsets ->
            val insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())

            contentView.updatePadding(
                top = insets.top, left = insets.left, right = insets.right,
                bottom = insets.bottom,
            )

            windowInsets
        }

        if (MediaStore.Audio.Media.RECORD_SOUND_ACTION == intent.action) {
            returnAudio = true
            toolbar.menu.clear()
        }

        doBindService()

    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("photoName", photoName)
        outState.putLong("photoTime", photoTime)
        super.onSaveInstanceState(outState)
    }

    private fun capturePhoto() {
        val name = "${UUID.randomUUID()}.jpg"
        val file = File(filesDir, "recording_photos/$name")
        file.parentFile!!.mkdirs()
        photoName = name
        photoTime = elapsedMs
        try {
            takePhoto.launch(FileProvider.getUriForFile(this, "$packageName.photos", file))
        } catch (e: android.content.ActivityNotFoundException) {
            photoName = null
            Toast.makeText(this, R.string.studio_camera_missing, Toast.LENGTH_LONG).show()
        }
    }

    private fun editNotes() {
        val edit = EditText(this).apply {
            setText(metadata.notes)
            hint = getString(R.string.studio_note_hint)
            minLines = 3
        }
        MaterialAlertDialogBuilder(this).setTitle(R.string.studio_notes)
            .setMessage(R.string.studio_transcript_after).setView(edit)
            .setPositiveButton(R.string.studio_save) { _, _ ->
                metadata.notes = edit.text.toString()
                startService(Intent(this, SoundRecorderService::class.java)
                    .setAction(SoundRecorderService.ACTION_NOTE)
                    .putExtra(SoundRecorderService.EXTRA_NOTE, metadata.notes))
            }.setNegativeButton(R.string.cancel, null).show()
    }

    public override fun onDestroy() {
        doUnbindService()
        super.onDestroy()
    }

    override fun onStart() {
        super.onStart()

        ContextCompat.registerReceiver(
            this,
            telephonyReceiver,
            IntentFilter(TelephonyManager.ACTION_PHONE_STATE_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    override fun onStop() {
        unregisterReceiver(telephonyReceiver)

        super.onStop()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)

        if (requestCode == PermissionManager.REQUEST_CODE) {
            if (permissionManager.hasEssentialPermissions()) {
                toggleAfterPermissionRequest()
            } else {
                permissionManager.onEssentialPermissionsDenied()
            }
        }
    }

    private fun setStatus(status: UiStatus) {
        applyUiStatus(status)
        if (autoStart) {
            autoStart = false
            if (status == UiStatus.READY) toggleSoundRecorder()
        }
    }

    private fun setVisualizerAmplitude(amplitude: Int) {
        if (uiStatus == UiStatus.RECORDING) metadata.addAmplitude(elapsedMs, amplitude)
        recordingWaveFormView.invalidate()
    }

    private fun setElapsedTime(milliseconds: Long) {
        elapsedMs = milliseconds
        elapsedTimeText.text = WaveFormView.formatTime(milliseconds, true)
        recordingWaveFormView.positionMs = milliseconds
    }

    private fun toggleAfterPermissionRequest() {
        Handler(Looper.getMainLooper()).postDelayed({ toggleSoundRecorder() }, 500)
    }

    private fun toggleSoundRecorder() {
        if (permissionManager.requestEssentialPermissions()) {
            return
        }

        if (uiStatus == UiStatus.READY) {
            // Start
            startService(
                Intent(this, SoundRecorderService::class.java)
                    .setAction(SoundRecorderService.ACTION_START)
                    .putExtra(SoundRecorderService.EXTRA_FILE_NAME, newRecordFileName)
            )
        } else {
            // Stop
            floatingActionButton.isEnabled = false
            floatingActionButton.setText(R.string.studio_saving)
            startService(
                Intent(this, SoundRecorderService::class.java)
                    .setAction(SoundRecorderService.ACTION_STOP)
            )
        }
    }

    private fun togglePause() {
        when (uiStatus) {
            UiStatus.RECORDING -> startService(
                Intent(this, SoundRecorderService::class.java)
                    .setAction(SoundRecorderService.ACTION_PAUSE)
            )

            UiStatus.PAUSED -> startService(
                Intent(this, SoundRecorderService::class.java)
                    .setAction(SoundRecorderService.ACTION_RESUME)
            )

            UiStatus.READY -> {}
        }
    }

    private fun applyUiStatus(status: UiStatus) {
        uiStatus = status
        floatingActionButton.isEnabled = true
        val active = status != UiStatus.READY
        findViewById<View>(R.id.markButton).isEnabled = active
        findViewById<View>(R.id.photoButton).isEnabled = active
        findViewById<View>(R.id.notesButton).isEnabled = active
        findViewById<TextView>(R.id.qualityTextView).setText(if (preferencesManager.recordInHighQuality)
            R.string.studio_quality_high else R.string.studio_quality_standard)
        if (UiStatus.READY == status) {
            titleTextView.text = getString(R.string.studio_ready)
            floatingActionButton.setIconResource(R.drawable.ic_mic)
            floatingActionButton.setText(R.string.studio_record)
            elapsedTimeText.text = WaveFormView.formatTime(0, true)
            pauseResumeImageView.isVisible = false
        } else {
            floatingActionButton.setIconResource(R.drawable.ic_stop)
            floatingActionButton.setText(R.string.studio_save)
            elapsedTimeText.isVisible = true
            recordingWaveFormView.isVisible = true
            pauseResumeImageView.isVisible = true
            val prDrawable: Drawable?
            if (UiStatus.PAUSED == status) {
                titleTextView.text = getString(R.string.sound_recording_title_paused)
                pauseResumeImageView.contentDescription = getString(R.string.resume)
                prDrawable = ContextCompat.getDrawable(this, R.drawable.avd_play_to_pause)
            } else {
                titleTextView.text = getString(R.string.sound_recording_title_working)
                pauseResumeImageView.contentDescription = getString(R.string.pause)
                prDrawable = ContextCompat.getDrawable(this, R.drawable.avd_pause_to_play)
            }
            pauseResumeImageView.tooltipText = pauseResumeImageView.contentDescription
            pauseResumeImageView.icon = prDrawable
            AnimatedVectorDrawable::class.safeCast(prDrawable)?.start()
        }
    }

    private fun doBindService() {
        bindService(
            Intent(this, SoundRecorderService::class.java),
            serviceConnection, BIND_AUTO_CREATE
        )
        isServiceBound = true
    }

    private fun doUnbindService() {
        service?.let {
            try {
                val msg = Message.obtain(
                    null,
                    SoundRecorderService.MSG_UNREGISTER_CLIENT
                )
                msg.replyTo = messenger
                it.send(msg)
            } catch (e: RemoteException) {
                // There is nothing special we need to do if the service
                // has crashed.
            }
        }

        if (isServiceBound) {
            unbindService(serviceConnection)
            isServiceBound = false
        }
    }

    private fun openSettings() {
        val intent = Intent(this, DialogActivity::class.java)
            .putExtra(
                DialogActivity.EXTRA_IS_RECORDING,
                uiStatus != UiStatus.READY
            )
        startActivity(intent)
    }

    private fun confirmLastResult() {
        val resultIntent = Intent().setData(preferencesManager.lastItemUri)
            .setFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        setResult(RESULT_OK, resultIntent)
        finish()
    }

    private fun discardLastResult() {
        preferencesManager.lastItemUri?.let {
            lifecycleScope.launch {
                model.deleteRecordings(it)
                preferencesManager.lastItemUri = null
            }
        }
        cancelResult(true)
    }

    private fun cancelResult(quit: Boolean) {
        setResult(RESULT_CANCELED, Intent())
        if (quit) {
            finish()
        }
    }

    private fun promptUser() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.confirm_result_title)
            .setMessage(R.string.confirm_result_message)
            .setPositiveButton(R.string.confirm) { _: DialogInterface?, _: Int ->
                confirmLastResult()
            }
            .setNegativeButton(R.string.discard) { _: DialogInterface?, _: Int ->
                discardLastResult()
            }
            .setNeutralButton(R.string.record_again) { _: DialogInterface?, _: Int ->
                cancelResult(false)
            }
            .setCancelable(false)
            .show()
    }

    private val newRecordFileName: String
        get() {
            val tag = locationHelper.currentLocationName?.let { "$it " } ?: ""
            val pattern = getString(R.string.studio_file_pattern)
            val formatter = DateTimeFormatter.ofPattern(pattern, Locale.getDefault())
            return tag + formatter.format(LocalDateTime.now()) + ".%1\$s"
        }

}
