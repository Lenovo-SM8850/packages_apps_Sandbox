/*
 * Copyright (C) 2025-2026 AxionOS Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.crdroid.sandbox.io

import android.app.AxSandboxManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.util.Log
import com.crdroid.sandbox.AppLock
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

class BackupManager(private val context: Context) {
    private val TAG = "BackupManager"
    private val VERSION = 1

    private val sandboxManager = context.getSystemService(AxSandboxManager::class.java)

    val isAvailable: Boolean
        get() = sandboxManager != null

    companion object {
        /** A backup must not be made of a half restored configuration. */
        private val LOCK = Any()

        /** The main user and its clone. */
        private val USER_IDS = listOf(0, 999)

        private const val DAMAGED = "The backup is damaged"

        /** The largest backup that is read. */
        const val MAX_BYTES = 64 * 1024 * 1024

        val SPOOF_KEYS = listOf(
            "adb_enabled",
            "development_settings_enabled",
            "adb_wifi_enabled",
            "package_verifier_user_consent",
            "verify_apps_over_usb",
            "accessibility_enabled",
            "enabled_accessibility_services",
            "accessibility_display_inversion_enabled"
        )
    }

    suspend fun exportConfig(uri: Uri): Boolean = withContext(Dispatchers.IO) {
        if (sandboxManager == null) return@withContext false

        try {
            val config = createConfig()

            // Truncates, so that nothing is left of a longer file that it replaces.
            context.contentResolver.openOutputStream(uri, "wt")?.use { os ->
                os.write(config.toByteArray())
            } ?: return@withContext false

            true
        } catch (e: Exception) {
            Log.e(TAG, "Error exporting config", e)
            false
        }
    }

    suspend fun importConfig(uri: Uri): Boolean = withContext(Dispatchers.IO) {
        if (sandboxManager == null) return@withContext false

        try {
            val config = context.contentResolver.openInputStream(uri)?.use {
                it.readNBytes(MAX_BYTES + 1)
            } ?: return@withContext false
            if (config.size > MAX_BYTES) throw IOException("The backup is too large")

            applyConfig(config.decodeToString()) == 0
        } catch (e: Throwable) {
            // Also an Error: a file within the limit can still be too large for the memory.
            Log.e(TAG, "Error importing config", e)
            false
        }
    }

    /**
     * Returns the configuration of all apps as JSON. Throws if the state of one cannot be read, so
     * that a restore does not remove its lock.
     */
    fun createConfig(): String = synchronized(LOCK) {
        val manager = checkNotNull(sandboxManager) { "Sandbox is not available" }
        val root = JSONObject()
        root.put("version", VERSION)
        root.put("timestamp", System.currentTimeMillis())

        val appsArray = JSONArray()
        for (userId in USER_IDS) {
            val lockablePackages = manager.getLockablePackages(userId) ?: emptyList()
            val hiddenPackages = manager.getHiddenPackages(userId) ?: emptyList()
            val allPackages = (lockablePackages + hiddenPackages).toSet()

            for (packageName in allPackages) {
                val appObj = JSONObject()
                appObj.put("packageName", packageName)
                appObj.put("userId", userId)

                val isLocked = hasLock(manager, packageName, userId)
                val isHidden = manager.isPackageHidden(packageName, userId)
                val isSandboxed = manager.isPackageSandboxed(packageName, userId)

                appObj.put("isLocked", isLocked)
                appObj.put("isHidden", isHidden)
                appObj.put("isSandboxed", isSandboxed)

                if (isSandboxed) {
                    val gids = manager.getRestrictedGids(packageName, userId)
                    if (gids != null && gids.isNotEmpty()) {
                        val gidsArray = JSONArray()
                        gids.forEach { gidsArray.put(it) }
                        appObj.put("restrictedGids", gidsArray)
                    }

                    val isolation = manager.isSandboxDataIsolationEnabled(packageName, userId)
                    appObj.put("dataIsolation", isolation)

                    val spoofObj = JSONObject()
                    for (key in SPOOF_KEYS) {
                        if (manager.isSpoofSettingEnabled(packageName, key, userId)) {
                            spoofObj.put(key, true)
                        }
                    }
                    if (spoofObj.length() > 0) {
                        appObj.put("spoofSettings", spoofObj)
                    }
                }
                appsArray.put(appObj)
            }
        }

        root.put("apps", appsArray)

        root.toString(2)
    }

    /**
     * Applies what [createConfig] returned and returns how many entries failed. Throws if [config]
     * is not valid as a whole, and then nothing was changed.
     */
    fun applyConfig(config: String): Int = synchronized(LOCK) {
        val manager = checkNotNull(sandboxManager) { "Sandbox is not available" }
        val entries = parse(config)

        var failed = 0
        val applied = mutableListOf<Entry>()
        for (entry in entries) {
            try {
                if (entry.userId !in USER_IDS) {
                    Log.w(TAG, "Config for an app of another user")
                    failed++
                } else if (applyEntry(manager, entry)) {
                    applied += entry
                }
            } catch (e: Throwable) {
                Log.e(TAG, "Error importing config for an app entry", e)
                // Continue with the next app
                failed++
            }
        }
        // The service ignores what it cannot do, such as hiding an app that has no launcher entry.
        // Checked after the last change, because it can also drop one while it saves another.
        for (entry in applied) {
            try {
                if (!isApplied(manager, entry)) {
                    Log.w(TAG, "Config for an app entry was not accepted")
                    failed++
                }
            } catch (e: Throwable) {
                Log.e(TAG, "Error checking config for an app entry", e)
                failed++
            }
        }
        failed
    }

    private class Entry(
        val packageName: String,
        val userId: Int,
        val isLocked: Boolean,
        val isHidden: Boolean,
        val isSandboxed: Boolean,
        val restrictedGids: Set<Int>,
        val dataIsolation: Boolean,
        /** Those of [SPOOF_KEYS] that are on. */
        val spoofSettings: Set<String>,
    )

    /** Checks all of [config]. The exceptions do not quote it. */
    private fun parse(config: String): List<Entry> {
        val root =
            try {
                JSONObject(config)
            } catch (e: Throwable) {
                // Also an Error: a damaged file can be nested too deeply. The message has content.
                Log.e(TAG, "Unreadable config: ${e.javaClass.name}")
                throw IllegalArgumentException(DAMAGED)
            }
        // The get functions of JSON would convert a value of another type.
        require(root.opt("version") == VERSION) { "Unsupported version" }
        val apps = root.opt("apps")
        require(apps is JSONArray) { DAMAGED }
        return List(apps.length()) { parseEntry(apps.opt(it)) }
    }

    private fun parseEntry(app: Any?): Entry {
        require(app is JSONObject) { DAMAGED }
        val packageName = app.opt("packageName")
        require(packageName is String && packageName.isNotEmpty()) { DAMAGED }
        val userId = app.opt("userId")
        require(userId is Int) { DAMAGED }

        val gids = mutableSetOf<Int>()
        if (app.has("restrictedGids")) {
            val array = app.opt("restrictedGids")
            require(array is JSONArray) { DAMAGED }
            for (i in 0 until array.length()) {
                val gid = array.opt(i)
                require(gid is Int) { DAMAGED }
                gids.add(gid)
            }
        }

        val spoofSettings = mutableSetOf<String>()
        if (app.has("spoofSettings")) {
            val settings = app.opt("spoofSettings")
            require(settings is JSONObject) { DAMAGED }
            for (key in settings.keys()) {
                if (boolean(settings, key) && key in SPOOF_KEYS) spoofSettings.add(key)
            }
        }

        return Entry(
            packageName,
            userId,
            // Every export has these three. Without one, an app would lose its lock unnoticed.
            boolean(app, "isLocked"),
            boolean(app, "isHidden"),
            boolean(app, "isSandboxed"),
            gids,
            app.has("dataIsolation") && boolean(app, "dataIsolation"),
            spoofSettings,
        )
    }

    private fun boolean(json: JSONObject, key: String): Boolean {
        val value = json.opt(key)
        require(value is Boolean) { DAMAGED }
        return value
    }

    /** Returns false if the app is not installed, and then nothing was changed. */
    private fun applyEntry(manager: AxSandboxManager, entry: Entry): Boolean {
        val packageName = entry.packageName
        val userId = entry.userId

        // Skip if the package is not installed on this device
        try {
            context.packageManager.getPackageInfoAsUser(packageName, 0, userId)
        } catch (e: PackageManager.NameNotFoundException) {
            Log.w(TAG, "Skipping config for uninstalled package: $packageName")
            return false
        }

        AppLock.setLocked(context, manager, packageName, userId, entry.isLocked)

        manager.setPackageHidden(packageName, entry.isHidden, userId)

        if (entry.isSandboxed) {
            manager.addSandboxedPackage(packageName, userId)
            manager.setRestrictedGids(packageName, entry.restrictedGids.toIntArray(), userId)
            manager.setSandboxDataIsolationEnabled(packageName, entry.dataIsolation, userId)
            for (key in SPOOF_KEYS) {
                manager.setSpoofSettingEnabled(
                    packageName, key, key in entry.spoofSettings, userId)
            }
        } else {
            manager.removeSandboxedPackage(packageName, userId)
        }
        return true
    }

    /** Whether the state of the app is what [applyEntry] should have set. */
    private fun isApplied(manager: AxSandboxManager, entry: Entry): Boolean {
        val packageName = entry.packageName
        val userId = entry.userId
        if (hasLock(manager, packageName, userId) != entry.isLocked ||
            manager.isPackageHidden(packageName, userId) != entry.isHidden ||
            manager.isPackageSandboxed(packageName, userId) != entry.isSandboxed) return false
        if (!entry.isSandboxed) return true

        val gids: IntArray? = manager.getRestrictedGids(packageName, userId)
        return gids?.toSet().orEmpty() == entry.restrictedGids &&
            manager.isSandboxDataIsolationEnabled(packageName, userId) == entry.dataIsolation &&
            SPOOF_KEYS.all { key ->
                manager.isSpoofSettingEnabled(packageName, key, userId) ==
                    (key in entry.spoofSettings)
            }
    }

    /** Throws if the state cannot be read. */
    private fun hasLock(manager: AxSandboxManager, packageName: String, userId: Int): Boolean =
        manager.getAppLockState(packageName, userId).hasAppLock() ||
            AppLock.readEnabled(packageName, userId)
}
