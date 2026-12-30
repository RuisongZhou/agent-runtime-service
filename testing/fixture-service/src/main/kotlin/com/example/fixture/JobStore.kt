package com.example.fixture

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.util.UUID

/** Persistent jobs and records with their idempotency keys. */
class JobStore private constructor(context: Context) : SQLiteOpenHelper(context, "fixture.db", null, 1) {
    sealed interface Started {
        class Job(val id: String, val created: Boolean) : Started
        data object Conflict : Started
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE jobs(id TEXT PRIMARY KEY, scope TEXT, key TEXT, arguments TEXT, caller TEXT, ends INTEGER, cancelled INTEGER DEFAULT 0, UNIQUE(scope, key))")
        db.execSQL("CREATE TABLE records(id TEXT PRIMARY KEY, scope TEXT, key TEXT, text TEXT, UNIQUE(scope, key))")
    }

    override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) = Unit

    fun start(scope: String, key: String, arguments: String, caller: String, millis: Long): Started = writableDatabase.transaction {
        rawQuery("SELECT id, arguments FROM jobs WHERE scope=? AND key=?", arrayOf(scope, key)).use {
            if (it.moveToFirst()) return@transaction if (it.getString(1) == arguments) Started.Job(it.getString(0), created = false) else Started.Conflict
        }
        val id = "job-${UUID.randomUUID()}"
        insertOrThrow("jobs", null, ContentValues().apply {
            put("id", id)
            put("scope", scope)
            put("key", key)
            put("arguments", arguments)
            put("caller", caller)
            put("ends", System.currentTimeMillis() + millis)
        })
        Started.Job(id, created = true)
    }

    fun state(id: String, caller: String): String? =
        readableDatabase.rawQuery("SELECT ends, cancelled FROM jobs WHERE id=? AND caller=?", arrayOf(id, caller)).use {
            when {
                !it.moveToFirst() -> null
                it.getInt(1) != 0 -> "cancelled"
                it.getLong(0) > System.currentTimeMillis() -> "running"
                else -> "done"
            }
        }

    /** Only a running job can still be cancelled. */
    fun cancel(id: String, caller: String): Boolean = writableDatabase.update(
        "jobs", ContentValues().apply { put("cancelled", 1) }, "id=? AND caller=? AND cancelled=0 AND ends>?",
        arrayOf(id, caller, System.currentTimeMillis().toString()),
    ) == 1

    fun countJobs(): Int = readableDatabase.rawQuery("SELECT count(*) FROM jobs", null).use { it.moveToFirst(); it.getInt(0) }

    fun putRecord(scope: String, key: String, text: String): String = writableDatabase.transaction {
        rawQuery("SELECT id FROM records WHERE scope=? AND key=?", arrayOf(scope, key)).use { if (it.moveToFirst()) return@transaction it.getString(0) }
        val id = "record-${UUID.randomUUID()}"
        insertOrThrow("records", null, ContentValues().apply { put("id", id); put("scope", scope); put("key", key); put("text", text) })
        id
    }

    fun countRecords(caller: String): Int =
        readableDatabase.rawQuery("SELECT count(*) FROM records WHERE scope LIKE ? || '/%'", arrayOf(caller)).use { it.moveToFirst(); it.getInt(0) }

    private inline fun <T> SQLiteDatabase.transaction(action: SQLiteDatabase.() -> T): T {
        beginTransaction()
        try {
            return action().also { setTransactionSuccessful() }
        } finally {
            endTransaction()
        }
    }

    companion object {
        private var instance: JobStore? = null

        @Synchronized
        fun of(context: Context): JobStore = instance ?: JobStore(context.applicationContext).also { instance = it }
    }
}
