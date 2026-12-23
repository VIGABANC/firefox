package org.mozilla.fenix.mediasaver

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/** Public job state only. Transport URLs and signed query strings never enter this database. */
internal class SaveLedger(context: Context) : SQLiteOpenHelper(context, "mediasaver-jobs.db", null, 1) {
    data class Job(val id: String, val state: String, val bytes: Long, val output: String?)
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE jobs (id TEXT PRIMARY KEY, batch TEXT NOT NULL, ordinal INTEGER NOT NULL, state TEXT NOT NULL, bytes INTEGER NOT NULL DEFAULT 0, output_uri TEXT, UNIQUE(batch, ordinal))")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    @Synchronized
    fun enqueue(batch: String, count: Int): List<String> {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val ids = (0 until count).map { index -> "$batch-$index" }
            ids.forEachIndexed { index, id ->
                db.insertWithOnConflict("jobs", null, ContentValues().apply {
                    put("id", id)
                    put("batch", batch)
                    put("ordinal", index)
                    put("state", "QUEUED")
                }, SQLiteDatabase.CONFLICT_IGNORE)
            }
            db.setTransactionSuccessful()
            return ids
        } finally {
            db.endTransaction()
        }
    }

    @Synchronized
    fun state(id: String): String? {
        readableDatabase.query("jobs", arrayOf("state"), "id=?", arrayOf(id), null, null, null).use {
            return if (it.moveToFirst()) it.getString(0) else null
        }
    }

    @Synchronized
    fun update(id: String, state: String, bytes: Long = 0, output: String? = null) {
        writableDatabase.update("jobs", ContentValues().apply {
            put("state", state)
            put("bytes", bytes)
            if (output != null) put("output_uri", output)
        }, "id=?", arrayOf(id))
    }

    @Synchronized
    fun recover() {
        writableDatabase.execSQL("UPDATE jobs SET state='NEEDS_SOURCE' WHERE state IN ('QUEUED','TRANSFERRING','VERIFYING','PUBLISHING')")
    }

    @Synchronized
    fun claim(id: String): Boolean {
        return writableDatabase.update("jobs", ContentValues().apply { put("state", "TRANSFERRING") },
            "id=? AND state IN ('QUEUED','FAILED','NEEDS_SOURCE')", arrayOf(id)) == 1
    }

    @Synchronized
    fun recent(): List<Job> {
        readableDatabase.query("jobs", arrayOf("id", "state", "bytes", "output_uri"), null, null,
            null, null, "rowid DESC", "30").use { cursor ->
            val jobs = ArrayList<Job>()
            while (cursor.moveToNext()) jobs.add(Job(cursor.getString(0), cursor.getString(1),
                cursor.getLong(2), if (cursor.isNull(3)) null else cursor.getString(3)))
            return jobs
        }
    }
}
