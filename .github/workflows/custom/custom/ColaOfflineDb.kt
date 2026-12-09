package com.k2fsa.sherpa.onnx

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

class ColaOfflineDb(context: Context) : SQLiteOpenHelper(context, "cola_memoria.db", null, 1) {

        override fun onCreate(db: SQLiteDatabase) {
                    db.execSQL(
                                    """
                                                CREATE TABLE eventos_pendientes (
                                                                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                                                                                    payload TEXT NOT NULL
                                                )
                                                            """.trimIndent()
                    )
        }

            override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}

                fun encolar(jsonPayload: String) {
                            writableDatabase.use { db ->
                                        val cv = ContentValues().apply { put("payload", jsonPayload) }
                                                    db.insert("eventos_pendientes", null, cv)
                                                            }
                }

                    fun obtenerLote(limite: Int = 20): List<Pair<Long, String>> {
                                val lista = mutableListOf<Pair<Long, String>>()
                                        readableDatabase.rawQuery(
                                                        "SELECT id, payload FROM eventos_pendientes ORDER BY id ASC LIMIT ?",
                                                                    arrayOf(limite.toString())
                                        ).use { cursor ->
                                                    while (cursor.moveToNext()) {
                                                                        lista.add(cursor.getLong(0) to cursor.getString(1))
                                                    }
                                        }
                                                return lista
                    }

                        fun eliminar(id: Long) {
                                    writableDatabase.delete("eventos_pendientes", "id = ?", arrayOf(id.toString()))
                        }
}

                                                    }}
                                                )
                    )
        }
}