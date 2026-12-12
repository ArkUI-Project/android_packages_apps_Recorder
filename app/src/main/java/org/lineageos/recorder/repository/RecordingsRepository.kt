/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 * Modified by ArkUI: user-selected audio import and failed-insert cleanup.
 */

package org.lineageos.recorder.repository

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import android.net.Uri
import android.media.MediaMetadataRetriever
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.lineageos.recorder.flow.RecordingsFlow
import java.io.File
import java.io.IOException

object RecordingsRepository {
    private val LOG_TAG = this::class.simpleName!!

    private const val ARTIST = "Recorder"

    private const val ALBUM = "Sound records"

    private const val PATH = "Recordings/${ALBUM}"
    private const val PATH_LEGACY = "Music/${ALBUM}"

    fun recordings(context: Context) = RecordingsFlow(context).flowData()

    suspend fun importAudio(context: Context, source: Uri, category: Int): Uri? = withContext(Dispatchers.IO) {
        var temporary: File? = null
        try {
            val name = context.contentResolver.query(source, arrayOf(OpenableColumns.DISPLAY_NAME),
                null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
                ?: "Recording.m4a"
            val mime = context.contentResolver.getType(source) ?: "audio/mp4"
            val duration = MediaMetadataRetriever().use {
                it.setDataSource(context, source)
                it.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0
            }
            if (duration <= 0) return@withContext null
            temporary = File.createTempFile("import-", ".${name.substringAfterLast('.', "m4a")}", context.cacheDir)
            context.contentResolver.openInputStream(source)?.use { input ->
                temporary.outputStream().use { input.copyTo(it) }
            } ?: return@withContext null
            val uri = addRecordingToContentProvider(context, temporary, mime, File(name).name,
                RecordingMetadata(source = category, durationMs = duration))?.let(Uri::parse)
                ?: return@withContext null
            uri
        } catch (e: Exception) {
            Log.e(LOG_TAG, "Failed to import audio", e)
            null
        } finally {
            temporary?.delete()
        }
    }

    suspend fun addRecordingToContentProvider(
        context: Context, file: File, mimeType: String, displayName: String = file.name,
        metadata: RecordingMetadata? = null,
    ) = withContext(Dispatchers.IO) {
        val contentResolver = context.contentResolver
        var pending: Uri? = null
        try {
            val uri = contentResolver.insert(
                MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                buildCv(displayName, mimeType)
            ) ?: throw IOException("Cannot create recording")
            pending = uri
            val size = contentResolver.openOutputStream(uri, "w")?.use { output ->
                file.inputStream().use { input -> input.copyTo(output) }
            }
            if (size == null || size == 0L || size != file.length()) {
                throw IOException("Incomplete recording")
            }
            // Install the source category before MediaStore observers can see the import.
            if (metadata != null) RecordingMetadata.save(context, uri, metadata)
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
                val duration = metadata?.durationMs ?: runCatching {
                    MediaMetadataRetriever().use {
                        it.setDataSource(file.absolutePath)
                        it.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
                    }
                }.getOrNull()
                duration?.let { put(MediaStore.Audio.Media.DURATION, it) }
            }
            if (contentResolver.update(uri, values, null, null) != 1) {
                throw IOException("Cannot publish recording")
            }
            pending = null
            if (!file.delete()) Log.w(LOG_TAG, "Failed to delete temporary recording")
            uri.toString()
        } catch (e: Exception) {
            Log.e(LOG_TAG, "Failed to write into MediaStore", e)
            null
        } finally {
            pending?.let { uri ->
                runCatching { contentResolver.delete(uri, null, null) }
                    .onFailure { Log.w(LOG_TAG, "Failed to remove pending row", it) }
                if (metadata != null) runCatching { RecordingMetadata.delete(context, uri) }
                    .onFailure { Log.w(LOG_TAG, "Failed to remove pending metadata", it) }
            }
        }
    }

    private fun buildCv(name: String, mimeType: String) = ContentValues().apply {
        put(MediaStore.Audio.Media.DISPLAY_NAME, name)
        put(MediaStore.Audio.Media.TITLE, name)
        put(MediaStore.Audio.Media.MIME_TYPE, mimeType)
        put(MediaStore.Audio.Media.ARTIST, ARTIST)
        put(MediaStore.Audio.Media.ALBUM, ALBUM)
        put(MediaStore.Audio.Media.DATE_ADDED, System.currentTimeMillis() / 1000L)
        put(
            MediaStore.Audio.Media.RELATIVE_PATH,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PATH
            } else {
                PATH_LEGACY
            }
        )
        put(MediaStore.Audio.Media.IS_PENDING, 1)
    }
}
