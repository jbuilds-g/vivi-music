package com.music.vivi.vivimusic.updater

import android.content.Context
import android.util.Log
import com.music.vivi.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import android.os.SystemClock
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val ACTIONS_URL = "https://api.github.com/repos/jbuilds-g/vivi-music/actions"
private const val RECENT_RUN_LIMIT = 10
private const val CATALOG_CACHE_MS = 5 * 60 * 1000L
private data class CachedBuild(val build: ActionsUpdate?, val checkedAt: Long)
private val catalogMutex = Mutex()
private val cachedBuilds = mutableMapOf<Pair<UpdateChannel, Boolean>, CachedBuild>()

enum class UpdateChannel(val branch: String) {
    MAIN("main"),
    DEVELOPMENT("development"),
}

data class ActionsUpdate(
    val runId: Long,
    val versionCode: Int,
    val size: Long,
    val digest: String,
    val title: String,
    val date: String,
    val channel: UpdateChannel,
) {
    val downloadUrl: String get() = artifactDownloadUrl(runId, versionCode, foss = !BuildConfig.CAST_AVAILABLE)
}

internal fun artifactDownloadUrl(runId: Long, versionCode: Int, foss: Boolean): String {
    val variant = if (foss) "Foss" else "Gms"
    return "https://nightly.link/jbuilds-g/vivi-music/actions/runs/$runId/Vivi-$variant-universal-release-vc$versionCode.zip"
}

internal fun updateArtifactVersion(name: String, foss: Boolean): Int? {
    val variant = if (foss) "Foss" else "Gms"
    val prefix = "Vivi-$variant-universal-release-vc"
    if (!name.startsWith(prefix)) return null
    return name.removePrefix(prefix).toIntOrNull()?.takeIf { it > 0 }
}

private fun readGitHubJson(url: String): JSONObject {
    val connection = URL(url).openConnection() as HttpURLConnection
    try {
        connection.connectTimeout = 10000
        connection.readTimeout = 15000
        connection.setRequestProperty("Accept", "application/vnd.github+json")
        return connection.inputStream.bufferedReader().use { JSONObject(it.readText()) }
    } finally {
        connection.disconnect()
    }
}

private fun latestBuild(channel: UpdateChannel, foss: Boolean): ActionsUpdate? {
    val runs = readGitHubJson(
        "$ACTIONS_URL/workflows/android.yml/runs?branch=${channel.branch}&event=push&status=success&per_page=$RECENT_RUN_LIMIT"
    ).getJSONArray("workflow_runs")
    for (index in 0 until runs.length()) {
        val run = runs.getJSONObject(index)
        val runId = run.getLong("id")
        val artifacts = readGitHubJson("$ACTIONS_URL/runs/$runId/artifacts").getJSONArray("artifacts")
        for (artifactIndex in 0 until artifacts.length()) {
            val artifact = artifacts.getJSONObject(artifactIndex)
            val version = updateArtifactVersion(artifact.getString("name"), foss) ?: continue
            val digest = artifact.optString("digest").removePrefix("sha256:")
            if (artifact.getBoolean("expired") || !digest.matches(Regex("[0-9a-f]{64}"))) continue
            return ActionsUpdate(
                runId = runId,
                versionCode = version,
                size = artifact.getLong("size_in_bytes"),
                digest = digest,
                title = run.optString("display_title"),
                date = artifact.getString("created_at"),
                channel = channel,
            )
        }
    }
    return null
}

suspend fun checkForUpdate(
    context: Context,
    onSuccess: (ActionsUpdate?) -> Unit,
    onError: () -> Unit,
    onNoBuild: () -> Unit = { onSuccess(null) },
    refresh: Boolean = false,
) {
    val channel = getUpdateChannel(context)
    try {
        val build = withContext(Dispatchers.IO) {
            catalogMutex.withLock {
                val key = channel to !BuildConfig.CAST_AVAILABLE
                val cached = cachedBuilds[key]
                if (!refresh && cached != null && SystemClock.elapsedRealtime() - cached.checkedAt < CATALOG_CACHE_MS) {
                    cached.build
                } else {
                    latestBuild(channel, foss = key.second).also {
                        cachedBuilds[key] = CachedBuild(it, SystemClock.elapsedRealtime())
                    }
                }
            }
        }
        if (getUpdateChannel(context) != channel) {
            onSuccess(null)
        } else if (build == null) {
            onNoBuild()
        } else {
            onSuccess(build.takeIf { it.versionCode > BuildConfig.VERSION_CODE })
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.e("UpdateCheck", "Could not check Actions builds for ${channel.branch}", e)
        onError()
    }
}
