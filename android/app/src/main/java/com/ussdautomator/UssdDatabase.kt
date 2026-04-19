package com.ussdautomator

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject

/**
 * SQLite persistence for saved tasks and execution history.
 *
 * Tables:
 *   tasks          — user-defined USSD task configurations
 *   execution_log  — one row per completed USSD run (success or failure)
 */
class UssdDatabase(context: Context) :
    SQLiteOpenHelper(context, "ussd_automator.db", null, 2) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE tasks (
                id                  INTEGER PRIMARY KEY AUTOINCREMENT,
                name                TEXT NOT NULL,
                ussd_code           TEXT NOT NULL,
                sequence            TEXT NOT NULL DEFAULT '[]',
                repeat_count        INTEGER NOT NULL DEFAULT 1,
                sim_slot            INTEGER NOT NULL DEFAULT -1,
                callback_url        TEXT NOT NULL DEFAULT '',
                success_callback_url TEXT NOT NULL DEFAULT '',
                created_at          INTEGER NOT NULL
            )
        """.trimIndent())

        db.execSQL("""
            CREATE TABLE execution_log (
                id          INTEGER PRIMARY KEY AUTOINCREMENT,
                ussd_code   TEXT NOT NULL,
                sequence    TEXT NOT NULL DEFAULT '[]',
                success     INTEGER NOT NULL,
                response    TEXT NOT NULL DEFAULT '',
                error       TEXT NOT NULL DEFAULT '',
                executed_at INTEGER NOT NULL
            )
        """.trimIndent())
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE tasks ADD COLUMN success_callback_url TEXT NOT NULL DEFAULT ''")
        }
    }

    // ── Tasks ─────────────────────────────────────────────────────────────────

    fun insertTask(task: JSONObject): Long {
        val values = ContentValues().apply {
            put("name", task.optString("name", "Unnamed"))
            put("ussd_code", task.optString("ussdCode"))
            put("sequence", task.optJSONArray("sequence")?.toString() ?: "[]")
            put("repeat_count", task.optInt("repeatCount", 1))
            put("sim_slot", task.optInt("simSlot", -1))
            put("callback_url", task.optString("callbackUrl", ""))
            put("success_callback_url", task.optString("successCallbackUrl", ""))
            put("created_at", System.currentTimeMillis())
        }
        return writableDatabase.insert("tasks", null, values)
    }

    fun updateTask(id: Long, task: JSONObject): Int {
        val values = ContentValues().apply {
            put("name", task.optString("name", "Unnamed"))
            put("ussd_code", task.optString("ussdCode"))
            put("sequence", task.optJSONArray("sequence")?.toString() ?: "[]")
            put("repeat_count", task.optInt("repeatCount", 1))
            put("sim_slot", task.optInt("simSlot", -1))
            put("callback_url", task.optString("callbackUrl", ""))
            put("success_callback_url", task.optString("successCallbackUrl", ""))
        }
        return writableDatabase.update("tasks", values, "id = ?", arrayOf(id.toString()))
    }

    fun deleteTask(id: Long): Int =
        writableDatabase.delete("tasks", "id = ?", arrayOf(id.toString()))

    /** Returns the first task whose name matches (case-insensitive), or null. */
    fun getTaskByName(name: String): JSONObject? {
        readableDatabase.rawQuery(
            "SELECT * FROM tasks WHERE LOWER(name) = LOWER(?) LIMIT 1",
            arrayOf(name)
        ).use { c ->
            if (!c.moveToFirst()) return null
            return JSONObject().apply {
                put("id", c.getLong(c.getColumnIndexOrThrow("id")))
                put("name", c.getString(c.getColumnIndexOrThrow("name")))
                put("ussdCode", c.getString(c.getColumnIndexOrThrow("ussd_code")))
                put("sequence", JSONArray(c.getString(c.getColumnIndexOrThrow("sequence"))))
                put("repeatCount", c.getInt(c.getColumnIndexOrThrow("repeat_count")))
                put("simSlot", c.getInt(c.getColumnIndexOrThrow("sim_slot")))
                put("callbackUrl", c.getString(c.getColumnIndexOrThrow("callback_url")))
                put("successCallbackUrl", c.getString(c.getColumnIndexOrThrow("success_callback_url")))
            }
        }
    }

    fun getAllTasks(): JSONArray {
        val result = JSONArray()
        readableDatabase.rawQuery("SELECT * FROM tasks ORDER BY created_at DESC", null).use { c ->
            while (c.moveToNext()) {
                result.put(JSONObject().apply {
                    put("id", c.getLong(c.getColumnIndexOrThrow("id")))
                    put("name", c.getString(c.getColumnIndexOrThrow("name")))
                    put("ussdCode", c.getString(c.getColumnIndexOrThrow("ussd_code")))
                    put("sequence", JSONArray(c.getString(c.getColumnIndexOrThrow("sequence"))))
                    put("repeatCount", c.getInt(c.getColumnIndexOrThrow("repeat_count")))
                    put("simSlot", c.getInt(c.getColumnIndexOrThrow("sim_slot")))
                    put("callbackUrl", c.getString(c.getColumnIndexOrThrow("callback_url")))
                    put("successCallbackUrl", c.getString(c.getColumnIndexOrThrow("success_callback_url")))
                    put("createdAt", c.getLong(c.getColumnIndexOrThrow("created_at")))
                })
            }
        }
        return result
    }

    // ── Execution log ──────────────────────────────────────────────────────────

    fun logExecution(
        ussdCode: String,
        sequence: List<String>,
        success: Boolean,
        response: String,
        error: String = ""
    ): Long {
        val values = ContentValues().apply {
            put("ussd_code", ussdCode)
            put("sequence", JSONArray(sequence).toString())
            put("success", if (success) 1 else 0)
            put("response", response)
            put("error", error)
            put("executed_at", System.currentTimeMillis())
        }
        return writableDatabase.insert("execution_log", null, values)
    }

    /** Returns the most recent [limit] log entries, newest first. */
    fun getHistory(limit: Int = 100): JSONArray {
        val result = JSONArray()
        readableDatabase.rawQuery(
            "SELECT * FROM execution_log ORDER BY executed_at DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                result.put(JSONObject().apply {
                    put("id", c.getLong(c.getColumnIndexOrThrow("id")))
                    put("ussdCode", c.getString(c.getColumnIndexOrThrow("ussd_code")))
                    put("sequence", JSONArray(c.getString(c.getColumnIndexOrThrow("sequence"))))
                    put("success", c.getInt(c.getColumnIndexOrThrow("success")) == 1)
                    put("response", c.getString(c.getColumnIndexOrThrow("response")))
                    put("error", c.getString(c.getColumnIndexOrThrow("error")))
                    put("executedAt", c.getLong(c.getColumnIndexOrThrow("executed_at")))
                })
            }
        }
        return result
    }

    fun clearHistory(): Int =
        writableDatabase.delete("execution_log", null, null)
}
