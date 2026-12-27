/*
 * SPDX-FileCopyrightText: Evolution X
 * SPDX-License-Identifier: Apache-2.0
 */
package com.crdroid.sandbox.io

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.UserHandle
import android.util.Log
import com.crdroid.sandbox.security.SandboxSecurityManager
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream

/**
 * Lets the app data backup of the system save the app configuration and put it back. Every reply is
 * a bundle, with [KEY_ERROR] if the call failed. The caller has to ask for the Sandbox lock first
 * if [METHOD_STATUS] says so.
 */
class ConfigBackupProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        if (UserHandle.getAppId(Binder.getCallingUid()) != Process.SYSTEM_UID) {
            throw SecurityException("Only the system can back up the configuration")
        }
        val reply = Bundle()
        try {
            val context = requireContext()
            extras?.getParcelable(KEY_FILE, ParcelFileDescriptor::class.java).use { file ->
                when (method) {
                    METHOD_BACKUP -> reply.putParcelable(KEY_FILE, backUp(context))
                    METHOD_RESTORE -> {
                        val input = requireNotNull(file) { "No file" }
                        reply.putInt(KEY_FAILED, restore(context, input))
                    }
                    METHOD_STATUS -> {
                        reply.putBoolean(
                            KEY_AUTHENTICATE,
                            SandboxSecurityManager(context).isSetup(),
                        )
                        reply.putBoolean(
                            KEY_AVAILABLE,
                            isMainUser() && BackupManager(context).isAvailable,
                        )
                    }
                    else -> throw IllegalArgumentException("Unknown method $method")
                }
            }
        } catch (e: Throwable) {
            // Also an Error: a damaged file can be nested too deeply or be too large to parse.
            Log.e(TAG, "Failed to answer $method", e)
            reply.putString(KEY_ERROR, e.message ?: e.javaClass.simpleName)
        }
        return reply
    }

    private fun backUp(context: Context): ParcelFileDescriptor {
        requireMainUser()
        val config = BackupManager(context).createConfig().toByteArray()
        val file = temporaryFile(context, config.inputStream())
        // The reply gets a copy of the descriptor, but does not close this one.
        Handler(Looper.getMainLooper()).postDelayed({ file.close() }, REPLY_MILLIS)
        return file
    }

    /** Returns how many entries failed. */
    private fun restore(context: Context, input: ParcelFileDescriptor): Int {
        requireMainUser()
        val file =
            ParcelFileDescriptor.AutoCloseInputStream(input).use { temporaryFile(context, it) }
        val config =
            ParcelFileDescriptor.AutoCloseInputStream(file).bufferedReader().use { it.readText() }
        return BackupManager(context).applyConfig(config)
    }

    /** The configuration is always that of the main user and its clone. */
    private fun isMainUser() = UserHandle.myUserId() == UserHandle.USER_SYSTEM

    private fun requireMainUser() = check(isMainUser()) { "Only for the main user" }

    /** Returns a copy of [input], opened at the start. The file has no name anymore. */
    private fun temporaryFile(context: Context, input: InputStream): ParcelFileDescriptor {
        val (out, file) = createTemporary(context)
        try {
            out.use {
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                var total = 0L
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > BackupManager.MAX_BYTES) throw IOException("The backup is too large")
                    out.write(buffer, 0, count)
                }
            }
            return file
        } catch (e: Throwable) {
            file.close()
            throw e
        }
    }

    /** Deleted before anything is written, so that a killed process leaves no content behind. */
    @Synchronized
    private fun createTemporary(context: Context): Pair<FileOutputStream, ParcelFileDescriptor> {
        // No other call is between creating and deleting its file, so a killed process left these.
        context.cacheDir
            .listFiles { file -> file.name.startsWith(TEMP_PREFIX) }
            ?.forEach { it.delete() }
        val file = File.createTempFile(TEMP_PREFIX, null, context.cacheDir)
        try {
            val out = FileOutputStream(file)
            try {
                return out to ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            } catch (e: Exception) {
                out.close()
                throw e
            }
        } finally {
            file.delete()
        }
    }

    override fun query(
        uri: Uri,
        projection: Array<String>?,
        selection: String?,
        selectionArgs: Array<String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<String>?,
    ): Int = 0

    private companion object {
        const val TAG = "ConfigBackupProvider"
        const val METHOD_BACKUP = "backup"
        const val METHOD_RESTORE = "restore"
        const val METHOD_STATUS = "status"
        const val KEY_FILE = "file"
        const val KEY_FAILED = "failed"
        const val KEY_ERROR = "error"
        const val KEY_AUTHENTICATE = "authenticate"
        const val KEY_AVAILABLE = "available"
        const val TEMP_PREFIX = "databackup-"
        const val REPLY_MILLIS = 10_000L
    }
}
