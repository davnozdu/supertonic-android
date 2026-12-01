package com.brahmadeo.supertonic.tts.ambience

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import java.io.File
import java.io.RandomAccessFile

/** Content-addressed cache. Logical paths/credits stay stable, one SHA256 owns one physical AAC file.
 * SQLite and a writer lock coordinate the app and :soundgen; no filesystem hard links are required. */
internal object AudioCacheStore {
    private val legacy = listOf("freesound-bank", "cloud-bank", "ambience-leveled")
    private var helper: SQLiteOpenHelper? = null
    private fun dir(context: Context) = File(context.filesDir, "sound-cache").apply { mkdirs() }
    fun blobs(context: Context) = File(dir(context), "blobs").apply { mkdirs() }
    @Synchronized private fun db(context: Context): SQLiteDatabase {
        if (helper == null) helper = object : SQLiteOpenHelper(context.applicationContext,
            File(dir(context), "index.db").path, null, 1) {
            override fun onCreate(db: SQLiteDatabase) {
                db.execSQL("CREATE TABLE aliases(path TEXT PRIMARY KEY, sha TEXT NOT NULL)")
                db.execSQL("CREATE TABLE meta(key TEXT PRIMARY KEY, value INTEGER NOT NULL)")
                db.execSQL("CREATE TABLE usage(path TEXT PRIMARY KEY, used INTEGER NOT NULL)")
            }
            override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
        }.apply { setWriteAheadLoggingEnabled(true) }
        return helper!!.writableDatabase
    }
    private fun path(context: Context, file: File): String {
        val relative = file.relativeTo(context.filesDir).path
        require(relative.substringBefore('/') in legacy && file.name.endsWith(".m4a"))
        return relative
    }
    private fun alias(db: SQLiteDatabase, path: String, sha: String) = db.execSQL(
        "INSERT OR REPLACE INTO aliases(path,sha) VALUES (?,?)", arrayOf(path, sha))
    @Synchronized private fun <T> writing(context: Context, work: () -> T): T =
        RandomAccessFile(File(dir(context), "writer.lock"), "rw").use { file ->
            file.channel.lock().use { work() }
        }

    fun resolve(context: Context, logical: File): File {
        val path = path(context, logical)
        val sha = db(context).rawQuery("SELECT sha FROM aliases WHERE path=?", arrayOf(path)).use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
        return sha?.takeIf { it.matches(Regex("[a-f0-9]{64}")) }?.let { File(blobs(context), "$it.m4a") }
            ?.takeIf { it.isFile && it.length() > 0 } ?: logical
    }

    /** Move legacy files only AFTER their durable alias exists. If interrupted, resolve falls back to the old file. */
    fun store(context: Context, logical: File, source: File, move: Boolean = false): File = writing(context) {
        val key = path(context, logical)
        require(source.isFile && source.length() > 0)
        val sha = if (source.parentFile == blobs(context) && source.name.matches(Regex("[a-f0-9]{64}\\.m4a")))
            source.nameWithoutExtension else AudioBlobs.hash(source)
        val blob = File(blobs(context), "$sha.m4a")
        if (!move) AudioBlobs.publish(source, blob, false)
        alias(db(context), key, sha)
        if (move) AudioBlobs.publish(source, blob, true)
        blob
    }

    fun consolidate(context: Context) = writing(context) {
        val db = db(context)
        val done = db.rawQuery("SELECT value FROM meta WHERE key='legacy_migrated'", null)
            .use { it.moveToFirst() && it.getInt(0) == 1 }
        if (done) return@writing
        val files = legacy.flatMap { File(context.filesDir, it).listFiles()?.filter { f ->
            f.isFile && f.extension == "m4a" && f.length() > 0
        }.orEmpty() }
        val rows = files.map { it to AudioBlobs.hash(it) }
        db.beginTransaction()
        try { for ((file, sha) in rows) alias(db, path(context, file), sha); db.setTransactionSuccessful() }
        finally { db.endTransaction() }
        var merged = 0; var saved = 0L
        for ((file, sha) in rows) {
            val blob = File(blobs(context), "$sha.m4a")
            if (blob.isFile) { merged++; saved += file.length() }
            AudioBlobs.publish(file, blob, true)
        }
        db.execSQL("INSERT OR REPLACE INTO meta(key,value) VALUES ('legacy_migrated',1)")
        Log.i("AudioCacheStore", "migrated=${rows.size} merged=$merged savedBytes=$saved")
    }

    fun touch(context: Context, path: String) {
        db(context).execSQL("INSERT OR REPLACE INTO usage(path,used) VALUES (?,MAX(?,COALESCE((SELECT used FROM usage WHERE path=?),0)))",
            arrayOf<Any>(path, System.currentTimeMillis(), path))
    }
    fun lastUses(context: Context): Map<String, Long> = buildMap {
        db(context).rawQuery("SELECT path,used FROM usage", null).use { c ->
            while (c.moveToNext()) put(c.getString(0), c.getLong(1))
        }
    }
    fun forget(context: Context, logical: List<File>) = writing(context) {
        val db = db(context)
        val candidates = logical.map { resolve(context, it) }.toSet()
        for (file in logical) db.delete("aliases", "path=?", arrayOf(path(context, file)))
        for (file in candidates) if (file.parentFile == blobs(context)) {
            val referenced = db.rawQuery("SELECT 1 FROM aliases WHERE sha=? LIMIT 1", arrayOf(file.nameWithoutExtension))
                .use { it.moveToFirst() }
            if (!referenced) file.delete()
        }
    }
}
