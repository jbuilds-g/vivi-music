package com.music.vivi.utils

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabase.CONFLICT_ABORT
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.sqlite.db.SupportSQLiteDatabase
import com.music.vivi.constants.*
import com.music.vivi.db.InternalDatabase
import com.music.vivi.db.MusicDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.coroutines.coroutineContext

internal object LibraryBackup {
    private const val SETTINGS_FILE = "settings.preferences_pb"
    private const val DATABASE_FILE = InternalDatabase.DB_NAME
    private const val MAX_DATABASE_BYTES = 1024L * 1024 * 1024
    private const val MAX_SETTINGS_BYTES = 1024L * 1024
    private val operation = Mutex()

    suspend fun write(context: Context, database: MusicDatabase, output: OutputStream) =
        withStage(context) { stage ->
            val snapshot = stage.resolve(DATABASE_FILE)
            database.runInTransaction {
                val source = File(requireNotNull(database.openHelper.writableDatabase.path))
                source.copyTo(snapshot)
                val wal = File(source.path + "-wal")
                if (wal.isFile) wal.copyTo(File(snapshot.path + "-wal"))
            }
            SQLiteDatabase.openDatabase(snapshot.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
                db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use {
                    check(it.moveToFirst() && it.getInt(0) == 0) { "Could not checkpoint backup" }
                }
                db.rawQuery("PRAGMA quick_check", null).use {
                    check(it.moveToFirst() && it.getString(0) == "ok") { "Invalid database snapshot" }
                }
            }

            val settings = stage.resolve(SETTINGS_FILE)
            val portable = mutablePreferencesOf().apply { copyPortableFrom(context.dataStore.data.first()) }
            if (portable.asMap().isNotEmpty()) {
                withSettingsStore(settings) { it.updateData { portable } }
            }
            check(snapshot.length() in 1..MAX_DATABASE_BYTES)
            check(settings.length() <= MAX_SETTINGS_BYTES)
            ZipOutputStream(output.buffered()).use { zip ->
                zip.add(snapshot)
                if (settings.isFile) zip.add(settings)
            }
        }

    // A false result means the database committed but applying the preferences failed.
    suspend fun restore(context: Context, database: MusicDatabase, input: InputStream): Boolean =
        withStage(context) { stage ->
            val archive = stage.resolve("import.zip")
            archive.outputStream().use { input.copyBounded(it, MAX_DATABASE_BYTES + 2 * MAX_SETTINGS_BYTES) }
            val snapshot = stage.resolve(DATABASE_FILE)
            val settings = stage.resolve(SETTINGS_FILE)
            ZipFile(archive).use { zip ->
                require(zip.size() in 1..2) { "Unexpected backup entries" }
                val entries = zip.entries().asSequence().toList()
                require(entries.all { it.name == DATABASE_FILE || it.name == SETTINGS_FILE })
                require(entries.count { it.name == DATABASE_FILE } == 1) { "Expected one database in backup" }
                require(entries.count { it.name == SETTINGS_FILE } <= 1) { "Duplicate settings entry" }
                zip.extract(DATABASE_FILE, snapshot, MAX_DATABASE_BYTES)
                if (zip.getEntry(SETTINGS_FILE) != null) zip.extract(SETTINGS_FILE, settings, MAX_SETTINGS_BYTES)
            }
            val portable = if (settings.isFile) {
                withSettingsStore(settings) { store ->
                    mutablePreferencesOf().apply { copyPortableFrom(store.data.first()) }
                }
            } else {
                mutablePreferencesOf()
            }

            val job = coroutineContext[Job]
            val incoming = InternalDatabase.openBackup(context, snapshot.absolutePath)
            try {
                val source = incoming.openHelper.writableDatabase
                source.query("PRAGMA integrity_check").use {
                    require(it.moveToFirst() && it.getString(0) == "ok") { "Damaged backup database" }
                }
                database.runInTransaction {
                    val target = database.openHelper.writableDatabase
                    val tables = target.libraryTables()
                    require(tables.toSet() == source.libraryTables().toSet()) { "Incompatible backup tables" }
                    target.execSQL("PRAGMA defer_foreign_keys=ON")
                    // Defer constraints and remove children first so cascades cannot remove restored rows.
                    val ordered = target.parentsFirst(tables)
                    for (table in ordered.asReversed()) target.execSQL("DELETE FROM ${quote(table)}")
                    for (table in ordered) {
                        job?.ensureActive()
                        target.copyRowsFrom(source, table, job)
                    }
                    target.query("PRAGMA foreign_key_check").use {
                        require(!it.moveToFirst()) { "Invalid relationships in backup database" }
                    }
                    job?.ensureActive()
                }
            } finally {
                incoming.close()
            }
            try {
                withContext(NonCancellable) {
                    if (portable.asMap().isNotEmpty()) {
                        context.dataStore.edit { it.copyPortableFrom(portable) }
                    }
                }
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportException(e)
                false
            }
        }

    private suspend fun <T> withStage(context: Context, block: suspend (File) -> T): T =
        withContext(Dispatchers.IO) {
            operation.withLock {
                val stage = kotlin.io.path.createTempDirectory(context.cacheDir.toPath(), "library-").toFile()
                try {
                    block(stage)
                } finally {
                    stage.deleteRecursively()
                }
            }
        }

    private suspend fun <T> withSettingsStore(
        file: File,
        block: suspend (androidx.datastore.core.DataStore<Preferences>) -> T,
    ): T {
        val job = Job()
        val store = PreferenceDataStoreFactory.create(
            scope = CoroutineScope(Dispatchers.IO + job),
            produceFile = { file },
        )
        return try {
            block(store)
        } finally {
            withContext(NonCancellable) { job.cancelAndJoin() }
        }
    }

    private fun MutablePreferences.copyPortableFrom(source: Preferences) {
        copyKeys(
            source, AppLanguageKey, ContentLanguageKey, ContentCountryKey, DarkModeKey, SelectedFontKey,
            AudioQualityKey, CrossfadeCurveKey, LyricsAnimationStyleKey, SongSortTypeKey,
            PlaylistSongSortTypeKey, ArtistSortTypeKey, AlbumSortTypeKey,
        )
        copyKeys(source, SelectedThemeColorKey, PlaybackPitchKey)
        copyKeys(source, CrossfadeDurationKey, PlaybackTempoKey)
        copyKeys(
            source, DynamicThemeKey, EnableHighRefreshRateKey, HideExplicitKey, HideVideoSongsKey,
            CrossfadeEnabledKey, SmartCrossfadeKey, CrossfadeGaplessKey, CrossfadeManualSkipKey,
            SkipSilenceKey, SkipSilenceInstantKey, LyricsRomanizeKey, LyricsRomanizeAllKey,
            LyricsRomanizeAsMainKey, LyricsPrioritizeSyncAccuracyKey, SongSortDescendingKey,
            PlaylistSongSortDescendingKey, ArtistSortDescendingKey, AlbumSortDescendingKey,
        )
    }

    private inline fun <reified T : Any> MutablePreferences.copyKeys(
        source: Preferences,
        vararg keys: Preferences.Key<T>,
    ) {
        val values = source.asMap()
        for (key in keys) {
            val value = values[key] ?: continue
            require(value is T) { "Invalid type for backup setting ${key.name}" }
            this[key] = value
        }
    }

    private fun ZipOutputStream.add(file: File) {
        putNextEntry(ZipEntry(file.name))
        file.inputStream().use { it.copyTo(this) }
        closeEntry()
    }

    private suspend fun ZipFile.extract(name: String, file: File, limit: Long) {
        val entry = requireNotNull(getEntry(name))
        require(!entry.isDirectory && entry.size in 0..limit)
        val crc = CRC32()
        getInputStream(entry).use { input ->
            file.outputStream().use { output ->
                require(input.copyBounded(output, entry.size, crc) == entry.size && crc.value == entry.crc) {
                    "Invalid backup entry"
                }
            }
        }
    }

    private suspend fun InputStream.copyBounded(output: OutputStream, limit: Long, crc: CRC32? = null): Long {
        var total = 0L
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            coroutineContext.ensureActive()
            val read = read(buffer)
            if (read < 0) return total
            total += read
            require(total <= limit) { "Backup exceeds the supported size" }
            crc?.update(buffer, 0, read)
            output.write(buffer, 0, read)
        }
    }

    private fun SupportSQLiteDatabase.libraryTables(): List<String> =
        query("SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT GLOB 'sqlite_*'").use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val name = cursor.getString(0)
                    if (name !in setOf("android_metadata", "room_master_table")) add(name)
                }
            }
        }

    private fun SupportSQLiteDatabase.parentsFirst(tables: List<String>): List<String> {
        val parents = tables.associateWith { table ->
            query("PRAGMA foreign_key_list(${quote(table)})").use { rows ->
                buildSet {
                    val column = rows.getColumnIndexOrThrow("table")
                    while (rows.moveToNext()) add(rows.getString(column))
                }
            }
        }
        val ordered = mutableListOf<String>()
        while (ordered.size < tables.size) {
            val next = tables.filter { it !in ordered && parents.getValue(it).all(ordered::contains) }
            check(next.isNotEmpty()) { "Unsupported cyclic library schema" }
            ordered += next
        }
        return ordered
    }

    private fun SupportSQLiteDatabase.copyRowsFrom(source: SupportSQLiteDatabase, table: String, job: Job?) {
        source.query("SELECT * FROM ${quote(table)}").use { rows ->
            val row = ContentValues(rows.columnCount)
            val columns = rows.columnNames
            while (rows.moveToNext()) {
                job?.ensureActive()
                row.clear()
                for ((index, name) in columns.withIndex()) {
                    when (rows.getType(index)) {
                        Cursor.FIELD_TYPE_NULL -> row.putNull(name)
                        Cursor.FIELD_TYPE_INTEGER -> row.put(name, rows.getLong(index))
                        Cursor.FIELD_TYPE_FLOAT -> row.put(name, rows.getDouble(index))
                        Cursor.FIELD_TYPE_STRING -> row.put(name, rows.getString(index))
                        Cursor.FIELD_TYPE_BLOB -> row.put(name, rows.getBlob(index))
                    }
                }
                check(insert(table, CONFLICT_ABORT, row) != -1L) { "Could not restore table $table" }
            }
        }
    }

    private fun quote(name: String): String = "\"${name.replace("\"", "\"\"")}\""
}
