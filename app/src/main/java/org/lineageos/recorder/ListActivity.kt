/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 * Modified by ArkUI: source-filtered library, audio import and built-in playback.
 */

package org.lineageos.recorder

import android.content.DialogInterface
import android.os.Bundle
import android.content.Intent
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import com.google.android.material.button.MaterialButtonToggleGroup
import org.lineageos.recorder.repository.RecordingMetadata
import org.lineageos.recorder.repository.RecordingsRepository
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.Observer
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.selection.SelectionPredicates
import androidx.recyclerview.selection.SelectionTracker
import androidx.recyclerview.selection.StorageStrategy
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.lineageos.recorder.ext.scheduleShowSoftInput
import org.lineageos.recorder.list.RecordingItemCallbacks
import org.lineageos.recorder.list.RecordingItemDetailsLookup
import org.lineageos.recorder.list.RecordingsAdapter
import org.lineageos.recorder.models.Recording
import org.lineageos.recorder.utils.RecordIntentHelper
import org.lineageos.recorder.viewmodels.RecordingsViewModel

class ListActivity : AppCompatActivity() {
    // View models
    private val model: RecordingsViewModel by viewModels()

    // Views
    private val contentView by lazy { findViewById<View>(android.R.id.content) }
    private val listEmptyTextView by lazy { findViewById<TextView>(R.id.listEmptyTextView) }
    private val listLoadingProgressBar by lazy { findViewById<ProgressBar>(R.id.listLoadingProgressBar) }
    private val listRecyclerView by lazy { findViewById<RecyclerView>(R.id.listRecyclerView) }
    private val toolbar by lazy { findViewById<Toolbar>(R.id.toolbar) }

    // System services
    private val inputMethodManager by lazy { getSystemService(InputMethodManager::class.java) }

    // Adapters
    private val recordingItemCallbacks = object : RecordingItemCallbacks {
        override fun onPlay(recording: Recording) {
            this@ListActivity.onPlay(recording)
        }

        override fun onShare(recording: Recording) {
            this@ListActivity.onShare(recording)
        }

        override fun onDelete(recording: Recording) {
            this@ListActivity.onDelete(recording)
        }

        override fun onRename(recording: Recording) {
            this@ListActivity.onRename(recording)
        }
    }
    private val recordingsAdapter by lazy { RecordingsAdapter(model, recordingItemCallbacks) }

    // Selection
    private var selectionTracker: SelectionTracker<Recording>? = null

    private val selectionTrackerObserver =
        object : SelectionTracker.SelectionObserver<Recording>() {
            override fun onSelectionChanged() {
                super.onSelectionChanged()

                updateSelection()
            }

            override fun onSelectionRefresh() {
                super.onSelectionRefresh()

                updateSelection()
            }

            override fun onSelectionRestored() {
                super.onSelectionRestored()

                updateSelection()
            }
        }

    private var actionMode: ActionMode? = null
    private var allRecordings = emptyList<Recording>()
    private var filterJob: Job? = null
    private var filterGeneration = 0L
    private var filtering = false
    private var source = 0
    private var importSource = 3
    private val importAudio = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) lifecycleScope.launch {
            listLoadingProgressBar.isVisible = true
            val result = RecordingsRepository.importAudio(this@ListActivity, uri, importSource)
            listLoadingProgressBar.isVisible = false
            if (result == null) Toast.makeText(this@ListActivity, R.string.studio_failed, Toast.LENGTH_LONG).show()
            refreshList()
        }
    }

    private val actionModeCallback = object : ActionMode.Callback {
        override fun onCreateActionMode(mode: ActionMode?, menu: Menu?): Boolean {
            menuInflater.inflate(
                R.menu.menu_list_action_mode,
                menu
            )
            return true
        }

        override fun onPrepareActionMode(mode: ActionMode?, menu: Menu?) = false

        override fun onActionItemClicked(mode: ActionMode?, item: MenuItem?) =
            selectionTracker?.selection?.toList()?.toTypedArray()?.takeUnless {
                it.isEmpty()
            }?.let { selection ->
                when (item?.itemId) {
                    R.id.deleteForever -> {
                        MaterialAlertDialogBuilder(this@ListActivity)
                            .setTitle(R.string.delete_selected_title)
                            .setMessage(getString(R.string.delete_selected_message))
                            .setPositiveButton(R.string.delete) { _: DialogInterface?, _: Int ->
                                lifecycleScope.launch {
                                    model.deleteRecordings(*selection)
                                }
                            }
                            .setNegativeButton(R.string.cancel, null)
                            .show()

                        true
                    }

                    R.id.share -> {
                        val uris = selection.map { it.uri }

                        startActivity(RecordIntentHelper.getShareIntents(uris, TYPE_AUDIO))

                        true
                    }

                    else -> false
                }
            } ?: false

        override fun onDestroyActionMode(mode: ActionMode?) {
            selectionTracker?.clearSelection()
        }
    }

    private val inSelectionModeObserver = Observer { inSelectionMode: Boolean ->
        if (inSelectionMode) {
            startSelectionMode()
        } else {
            endSelectionMode()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContentView(R.layout.activity_list)

        // Setup edge-to-edge
        WindowCompat.setDecorFitsSystemWindows(window, false)

        setSupportActionBar(toolbar)
        supportActionBar?.setDisplayShowTitleEnabled(false)
        importSource = savedInstanceState?.getInt("importSource", 3) ?: 3
        source = savedInstanceState?.getInt("source", 0) ?: 0
        findViewById<View>(R.id.newRecording).setOnClickListener {
            startActivity(Intent(this, RecorderActivity::class.java).putExtra("auto_start", true))
        }
        findViewById<MaterialButtonToggleGroup>(R.id.sourceFilters).apply {
            val ids = listOf(R.id.filterAll, R.id.filterRecorder, R.id.filterCalls, R.id.filterApps)
            check(ids[source.coerceIn(0, 3)])
            addOnButtonCheckedListener { _, id, checked ->
                if (checked) { source = ids.indexOf(id); selectionTracker?.clearSelection(); refreshList() }
            }
        }

        listRecyclerView.layoutManager = LinearLayoutManager(this)
        listRecyclerView.adapter = recordingsAdapter

        ViewCompat.setOnApplyWindowInsetsListener(contentView) { _, windowInsets ->
            val insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())

            contentView.updatePadding(
                top = insets.top,
                bottom = insets.bottom,
                left = insets.left,
                right = insets.right,
            )

            windowInsets
        }

        selectionTracker = SelectionTracker.Builder(
            "recordings",
            listRecyclerView,
            recordingsAdapter.itemKeyProvider,
            RecordingItemDetailsLookup(listRecyclerView),
            StorageStrategy.createParcelableStorage(Recording::class.java),
        ).withSelectionPredicate(
            SelectionPredicates.createSelectAnything()
        ).build().also {
            recordingsAdapter.selectionTracker = it
            it.addObserver(selectionTrackerObserver)
        }

        model.inSelectionMode.observe(this, inSelectionModeObserver)

        lifecycleScope.launch {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                model.recordings.collectLatest {
                    allRecordings = it
                    refreshList()

                    listLoadingProgressBar.isVisible = false

                    if (it.isEmpty()) {
                        endSelectionMode()
                    }
                }
            }
        }
    }

    fun onPlay(recording: Recording) {
        startActivity(Intent(this, PlaybackActivity::class.java).setData(recording.uri))
    }

    fun onShare(recording: Recording) {
        startActivity(RecordIntentHelper.getShareIntent(recording.uri, TYPE_AUDIO))
    }

    fun onDelete(recording: Recording) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.delete_title)
            .setMessage(R.string.delete_recording_message)
            .setPositiveButton(R.string.delete) { _: DialogInterface?, _: Int ->
                lifecycleScope.launch {
                    model.deleteRecordings(recording)
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    fun onRename(recording: Recording) {
        lateinit var alertDialog: AlertDialog
        lateinit var editText: EditText

        val onConfirm = {
            editText.text?.takeIf { it.isNotEmpty() }?.let { editable ->
                lifecycleScope.launch {
                    if (!model.renameRecording(recording, editable.toString())) {
                        Toast.makeText(this@ListActivity, R.string.studio_failed, Toast.LENGTH_LONG).show()
                    }
                }

                true
            } ?: false
        }

        val view = layoutInflater.inflate(
            R.layout.dialog_content_rename,
            null,
            false
        )
        editText = view.findViewById<EditText>(R.id.nameEditText).apply {
            setText(recording.title)
            setSelection(0, recording.title.length)
            setOnEditorActionListener { _, actionId, _ ->
                when (actionId) {
                    EditorInfo.IME_ACTION_UNSPECIFIED,
                    EditorInfo.IME_ACTION_DONE -> {
                        onConfirm().also {
                            if (it) {
                                alertDialog.dismiss()
                            }
                        }
                    }

                    else -> false
                }
            }
        }

        alertDialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.list_edit_title)
            .setView(view)
            .setPositiveButton(R.string.list_edit_confirm) { _, _ -> onConfirm() }
            .setNegativeButton(R.string.cancel, null)
            .show()
            .also {
                editText.requestFocus()
                inputMethodManager.scheduleShowSoftInput(editText, 0)
            }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        super.onCreateOptionsMenu(menu)
        val inflater = menuInflater
        inflater.inflate(R.menu.menu_list, menu)
        menu.add(0, 100, 0, R.string.settings_title).setIcon(R.drawable.ic_settings)
            .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        menu.add(0, 101, 1, R.string.studio_import)
        return true
    }

    override fun onPrepareOptionsMenu(menu: Menu): Boolean {
        val deleteAllItem = menu.findItem(R.id.action_delete_all)
        val hasItems = !filtering && recordingsAdapter.itemCount > 0
        deleteAllItem.setEnabled(hasItems)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem) = when (item.itemId) {
        100 -> { startActivity(Intent(this, DialogActivity::class.java)); true }
        101 -> {
            MaterialAlertDialogBuilder(this).setTitle(R.string.studio_import_source)
                .setItems(arrayOf(getString(R.string.studio_recorder), getString(R.string.studio_calls),
                    getString(R.string.studio_apps))) { _, which ->
                    importSource = which + 1
                    importAudio.launch(arrayOf("audio/*"))
                }.show()
            true
        }
        R.id.action_delete_all -> {
            promptDeleteAllRecordings()
            true
        }

        else -> false
    }

    private fun updateSelection() {
        model.inSelectionMode.value = selectionTracker?.hasSelection() == true

        selectionTracker?.selection?.count()?.takeIf { it > 0 }?.let {
            startSelectionMode().apply {
                title = resources.getQuantityString(
                    R.plurals.recording_selection_count, it, it
                )
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("source", source)
        outState.putInt("importSource", importSource)
        super.onSaveInstanceState(outState)
    }

    override fun onResume() {
        super.onResume()
        refreshList()
    }

    private fun refreshList() {
        filterJob?.cancel()
        val generation = ++filterGeneration
        val category = source
        val recordings = allRecordings
        filtering = true
        invalidateOptionsMenu()
        filterJob = lifecycleScope.launch {
            val visible = if (category == 0) recordings else withContext(Dispatchers.IO) {
                recordings.filter {
                    ensureActive()
                    RecordingMetadata.read(applicationContext, it.uri).source == category
                }
            }
            recordingsAdapter.submitList(visible) {
                if (generation == filterGeneration) {
                    filtering = false
                    changeEmptyView(visible.isEmpty())
                    invalidateOptionsMenu()
                }
            }
        }
    }

    private fun startSelectionMode() = actionMode ?: toolbar.startActionMode(
        actionModeCallback
    ).also {
        actionMode = it
    }

    private fun endSelectionMode() {
        actionMode?.finish()
        actionMode = null
    }

    override fun onActionModeFinished(mode: ActionMode) {
        super.onActionModeFinished(mode)
        endSelectionMode()
    }

    private fun changeEmptyView(isEmpty: Boolean) {
        listEmptyTextView.isVisible = isEmpty
        listRecyclerView.isVisible = !isEmpty
    }

    private fun promptDeleteAllRecordings() {
        if (filtering || recordingsAdapter.itemCount == 0) {
            return
        }

        val recordings = recordingsAdapter.currentList.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.delete_all_title)
            .setMessage(getString(R.string.delete_all_message))
            .setPositiveButton(R.string.delete) { _: DialogInterface?, _: Int ->
                lifecycleScope.launch {
                    model.deleteRecordings(*recordings)
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    companion object {
        private const val TYPE_AUDIO = "audio/*"
    }
}
