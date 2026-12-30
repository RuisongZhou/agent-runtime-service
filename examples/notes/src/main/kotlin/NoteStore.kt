package com.example.notes

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

data class Note(val id: Long, val text: String)

class NoteStore(context: Context, name: String? = "notes.db") : SQLiteOpenHelper(context, name, null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE note (id INTEGER PRIMARY KEY AUTOINCREMENT, caller TEXT NOT NULL, " +
                "key TEXT NOT NULL, text TEXT NOT NULL, UNIQUE (caller, key))",
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    /** 键已存在时返回原来的 id。键相同而内容不同时返回 null。 */
    fun add(caller: String, key: String, text: String): Long? {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val known = db.rawQuery("SELECT id, text FROM note WHERE caller = ? AND key = ?", arrayOf(caller, key))
                .use { if (it.moveToFirst()) Note(it.getLong(0), it.getString(1)) else null }
            if (known != null) return known.id.takeIf { known.text == text }
            val values = ContentValues().apply { put("text", text); put("caller", caller); put("key", key) }
            val id = db.insertOrThrow("note", null, values)
            db.setTransactionSuccessful()
            return id
        } finally {
            db.endTransaction()
        }
    }

    /** 新的在前。[query] 为 null 时不过滤。所有获得授权的调用方看到同一份记事。 */
    fun search(query: String?, limit: Int): List<Note> {
        val where = if (query == null) "" else "WHERE instr(text, ?) > 0 "
        val args = listOfNotNull(query).toTypedArray()
        return readableDatabase.rawQuery("SELECT id, text FROM note ${where}ORDER BY id DESC LIMIT $limit", args).use {
            buildList { while (it.moveToNext()) add(Note(it.getLong(0), it.getString(1))) }
        }
    }

    companion object {
        private var shared: NoteStore? = null

        @Synchronized
        fun of(context: Context): NoteStore = shared ?: NoteStore(context.applicationContext).also { shared = it }
    }
}
