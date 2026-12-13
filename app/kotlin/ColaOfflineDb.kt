package com.k2fsa.sherpa.onnx

import android.content.ContentValues
import android.content.Context
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONObject
import java.util.UUID

class ColaOfflineDb(context: Context) :
    SQLiteOpenHelper(context, "cola_memoria.db", null, 2), LocalQueueStorage {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE eventos_pendientes (id INTEGER PRIMARY KEY AUTOINCREMENT, payload TEXT NOT NULL, " +
            "estado INTEGER NOT NULL DEFAULT 0, reintentos INTEGER NOT NULL DEFAULT 0, error TEXT)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE eventos_pendientes ADD COLUMN estado INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE eventos_pendientes ADD COLUMN reintentos INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE eventos_pendientes ADD COLUMN error TEXT")
        }
    }

    @Synchronized
    fun encolar(jsonPayload: String) {
        val cv = ContentValues()
        cv.put("payload", jsonPayload)
        writableDatabase.insert("eventos_pendientes", null, cv)
    }

    @Synchronized
    override fun obtenerPendientes(limite: Int): List<FilaCola> {
        val db = writableDatabase
        val lista = ArrayList<FilaCola>()
        val reescribir = ArrayList<Pair<Long, String>>()
        db.rawQuery("SELECT id, payload FROM eventos_pendientes WHERE estado = 0 ORDER BY id ASC LIMIT ?",
            arrayOf(limite.toString())).use { c ->
            while (c.moveToNext()) {
                val rowId = c.getLong(0)
                var payload = c.getString(1)
                var uuid = ""
                try {
                    val o = JSONObject(payload)
                    uuid = o.optString("id", "")
                    if (uuid.isEmpty()) {
                        uuid = UUID.randomUUID().toString()
                        o.put("id", uuid)
                        payload = o.toString()
                        reescribir.add(Pair(rowId, payload))
                    }
                } catch (_: Exception) {}
                lista.add(FilaCola(rowId, uuid, payload))
            }
        }
        for (par in reescribir) {
            val cv = ContentValues()
            cv.put("payload", par.second)
            db.update("eventos_pendientes", cv, "id = ?", arrayOf(par.first.toString()))
        }
        return lista
    }

    @Synchronized
    override fun marcarSincronizado(rowId: Long) {
        writableDatabase.delete("eventos_pendientes", "id = ?", arrayOf(rowId.toString()))
    }

    @Synchronized
    override fun marcarErrorPermanente(rowId: Long, detalle: String) {
        val db = writableDatabase
        val cv = ContentValues()
        cv.put("estado", 2)
        cv.put("error", detalle.take(300))
        db.update("eventos_pendientes", cv, "id = ?", arrayOf(rowId.toString()))
        db.execSQL("DELETE FROM eventos_pendientes WHERE estado = 2 AND id NOT IN " +
            "(SELECT id FROM eventos_pendientes WHERE estado = 2 ORDER BY id DESC LIMIT 200)")
    }

    @Synchronized
    override fun registrarReintento(rowId: Long) {
        writableDatabase.execSQL("UPDATE eventos_pendientes SET reintentos = reintentos + 1 WHERE id = ?", arrayOf<Any>(rowId))
    }

    @Synchronized
    override fun contarPendientes(): Int =
        DatabaseUtils.queryNumEntries(writableDatabase, "eventos_pendientes", "estado = 0").toInt()

    @Synchronized
    override fun contarErrores(): Int =
        DatabaseUtils.queryNumEntries(writableDatabase, "eventos_pendientes", "estado = 2").toInt()
}
