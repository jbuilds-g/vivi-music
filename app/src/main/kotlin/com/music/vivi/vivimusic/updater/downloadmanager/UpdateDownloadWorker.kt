/**
 * vivimusic Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */
package com.music.vivi.vivimusic.updater.downloadmanager

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import androidx.core.content.pm.PackageInfoCompat
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.music.vivi.BuildConfig
import com.music.vivi.constants.AutoBackupBeforeUpdateKey
import com.music.vivi.constants.AutoBackupEnabledKey
import com.music.vivi.utils.AutoBackupHelper
import com.music.vivi.utils.dataStore
import com.music.vivi.utils.get
import com.music.vivi.vivimusic.updater.artifactDownloadUrl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipFile

private const val MAX_UPDATE_BYTES = 128L * 1024 * 1024

class UpdateDownloadWorker(private val context: Context, workerParams: WorkerParameters) :
    CoroutineWorker(context, workerParams) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val artifactId = inputData.getLong("artifact_id", 0)
        val versionCode = inputData.getInt("version_code", 0)
        val size = inputData.getLong("size", 0)
        val digest = inputData.getString("digest")
        if (artifactId <= 0 || versionCode <= BuildConfig.VERSION_CODE || size !in 1..MAX_UPDATE_BYTES ||
            digest == null || !digest.matches(Regex("[0-9a-f]{64}"))
        ) return@withContext Result.failure()

        val downloadDir = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: return@withContext Result.failure(), "vivi_updates")
        if (!downloadDir.isDirectory && !downloadDir.mkdirs()) return@withContext Result.failure()
        val archive = File(downloadDir, "$id.zip")
        val apk = File(downloadDir, "vivi-update-$id.apk")
        var verified = false
        try {
            downloadArchive(artifactId, archive, size, digest)
            ZipFile(archive).use { zip ->
                val apkEntries = zip.entries().asSequence().filter { !it.isDirectory && it.name.endsWith(".apk") }.toList()
                val entry = apkEntries.single()
                require(entry.name == if (BuildConfig.CAST_AVAILABLE) "Vivi-Gms-universal-release.apk" else "Vivi-Foss-universal-release.apk")
                require(entry.size in 1..MAX_UPDATE_BYTES)
                zip.getInputStream(entry).use { input ->
                    apk.outputStream().use { output ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        var bytes = 0L
                        while (true) {
                            coroutineContext.ensureActive()
                            val read = input.read(buffer)
                            if (read < 0) break
                            bytes += read
                            require(bytes <= entry.size)
                            output.write(buffer, 0, read)
                        }
                        require(bytes == entry.size)
                    }
                }
            }
            verifyApk(apk, versionCode)
            val backupFailed = try {
                val enabled = context.dataStore[AutoBackupEnabledKey] ?: true
                val beforeUpdate = context.dataStore[AutoBackupBeforeUpdateKey] ?: true
                enabled && beforeUpdate && !AutoBackupHelper.performBackup(context, "before_update")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag("UpdateDownloadWorker").e(e, "Could not back up before update")
                true
            }
            verified = true
            Result.success(workDataOf("file_path" to apk.absolutePath, "backup_failed" to backupFailed))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.tag("UpdateDownloadWorker").e(e, "Could not download or verify the update")
            Result.failure()
        } finally {
            archive.delete()
            if (!verified) apk.delete()
        }
    }

    private suspend fun downloadArchive(artifactId: Long, target: File, size: Long, digest: String) {
        val connection = URL(artifactDownloadUrl(artifactId)).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 15000
            connection.readTimeout = 30000
            require(connection.responseCode == HttpURLConnection.HTTP_OK)
            val hash = MessageDigest.getInstance("SHA-256")
            var bytes = 0L
            connection.inputStream.use { input ->
                target.outputStream().use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    var previousPercent = -1
                    while (true) {
                        kotlin.coroutines.coroutineContext.ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        bytes += read
                        require(bytes <= size)
                        output.write(buffer, 0, read)
                        hash.update(buffer, 0, read)
                        val percent = (bytes * 100 / size).toInt()
                        if (percent != previousPercent) {
                            setProgress(workDataOf("progress" to percent / 100f))
                            previousPercent = percent
                        }
                    }
                }
            }
            require(bytes == size && hash.digest().joinToString("") { "%02x".format(it) } == digest)
        } finally {
            connection.disconnect()
        }
    }

    @Suppress("DEPRECATION")
    private fun verifyApk(apk: File, versionCode: Int) {
        val manager = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        val installed = manager.getPackageInfo(context.packageName, flags)
        val candidate = requireNotNull(manager.getPackageArchiveInfo(apk.absolutePath, flags))
        require(candidate.packageName == context.packageName)
        require(PackageInfoCompat.getLongVersionCode(candidate) == versionCode.toLong())
        require(PackageInfoCompat.getLongVersionCode(candidate) > PackageInfoCompat.getLongVersionCode(installed))
        val installedSigners = if (Build.VERSION.SDK_INT >= 28) installed.signingInfo?.apkContentsSigners else installed.signatures
        val candidateSigners = if (Build.VERSION.SDK_INT >= 28) candidate.signingInfo?.apkContentsSigners else candidate.signatures
        require(!installedSigners.isNullOrEmpty() && installedSigners.toSet() == candidateSigners?.toSet())
    }
}
