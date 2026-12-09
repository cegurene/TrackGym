package com.example.gimnasio.data.sync

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import androidx.sqlite.db.SupportSQLiteDatabase
import com.example.gimnasio.data.GymDatabase
import com.example.gimnasio.data.preferences.AccountPreferencesRepository
import com.example.gimnasio.data.preferences.AccountSession
import com.google.firebase.auth.FirebaseAuth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

import java.io.File
import java.security.MessageDigest

class InitialCloudSyncService(
    context: Context,
    private val accountPreferencesRepository: AccountPreferencesRepository,
    private val cloudSnapshotRepository: CloudSnapshotRepository = HybridCloudSnapshotRepository(context)
) {
    private val appContext = context.applicationContext
    private val database = GymDatabase.getDatabase(context)
    private val tables = listOf(
        "rutinas",
        "ejercicios",
        "rutina_ejercicio",
        "entrenamientos",
        "entrenamiento_ejercicio",
        "series"
    )

    private companion object {
        // Compartido por todas las instancias: login, arranque y cambios de datos pueden pedir
        // una sincronización casi a la vez, y solo debe haber una en marcha.
        val syncMutex = Mutex()
    }

    /**
     * Punto de entrada único. Siempre se ejecuta fuera del hilo principal (volcado de tablas,
     * JSON, SHA-256 y restauración eran trabajo de CPU/disco en el hilo de la UI), de una en una,
     * y un fallo inesperado nunca tumba la app: se registra y se reintenta en la siguiente
     * sincronización.
     */
    suspend fun syncIfNeeded(session: AccountSession) {
        withContext(Dispatchers.IO) {
            syncMutex.withLock {
                try {
                    syncIfNeededInternal(session)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e("InitialCloudSync", "Fallo inesperado al sincronizar", e)
                }
            }
        }
    }

    private suspend fun syncIfNeededInternal(session: AccountSession) {
        val loggedSession = session as? AccountSession.LoggedIn ?: return
        val userId = resolveUserId()
        if (userId == null) {
            // Sesión local sin usuario de Firebase (p. ej. tras restaurar la app en otro móvil):
            // no se sincroniza hasta que se vuelva a iniciar sesión.
            Log.w("InitialCloudSync", "Sin usuario de Firebase Auth: no se sincroniza")
            return
        }
        val db = database.openHelper.writableDatabase

        val localHasData = hasLocalData(db)
        val remoteResult = runCatching { cloudSnapshotRepository.getSnapshot(userId) }
        if (remoteResult.isFailure) {
            // No se ha podido leer la nube y no hay copia local: no sabemos qué contiene, así que
            // no se restaura ni se sube nada. Se reintentará en la siguiente sincronización.
            return
        }
        val remotePayload = remoteResult.getOrNull()

        val remoteTablesContent = remotePayload?.let { extractTablesJson(it) }
        val remoteHash = remoteTablesContent?.let { calculateHash(it) }
        val lastSyncedHash = loggedSession.lastSyncRemoteHash

        val localPayload = buildSnapshotPayload(db)
        val localTablesContent = extractTablesJson(localPayload)
        val localHash = calculateHash(localTablesContent)

        when {
            // Caso 1: No hay datos locales pero sí remotos -> Restaurar
            !localHasData && !remotePayload.isNullOrBlank() -> {
                if (restoreSnapshot(db, remotePayload)) {
                    accountPreferencesRepository.updateLastSyncRemoteHash(remoteHash)
                }
            }

            // Caso 2: El contenido remoto ha cambiado desde la última vez (ej: edición manual en Firebase)
            // Priorizamos lo remoto para permitir correcciones manuales del usuario.
            remotePayload != null && remoteHash != null && remoteHash != lastSyncedHash -> {
                // Con un entrenamiento en curso NO se restaura: borraría todas las tablas, también
                // el entrenamiento activo. Se aplaza a la primera sincronización posterior a
                // finalizarlo o cancelarlo (y tampoco se sube nada mientras tanto).
                if (!hasActiveWorkout(db)) {
                    // Red de seguridad: copia de lo local antes de sobrescribirlo con lo remoto.
                    if (localHasData) backupLocalBeforeRestore(localPayload)
                    if (restoreSnapshot(db, remotePayload)) {
                        accountPreferencesRepository.updateLastSyncRemoteHash(remoteHash)
                    }
                }
            }

            // Caso 3: El contenido local ha cambiado y lo remoto sigue igual que nuestra última sincronización
            // Nunca se sube una base de datos local vacía: sobrescribiría con "nada" la copia de la nube.
            localHasData && localHash != remoteHash -> {
                val success = runCatching {
                    cloudSnapshotRepository.saveSnapshot(userId = userId, payload = localPayload)
                }.isSuccess
                if (success) {
                    accountPreferencesRepository.updateLastSyncRemoteHash(localHash)
                }
            }
        }

        if (loggedSession.needsInitialSync) {
            accountPreferencesRepository.markInitialSyncCompleted()
        }
    }

    private fun extractTablesJson(payload: String): String {
        return runCatching {
            val json = JSONObject(payload)
            json.optJSONObject("tables")?.toString() ?: ""
        }.getOrDefault("")
    }

    private fun calculateHash(content: String): String {
        if (content.isEmpty()) return ""
        val digest = MessageDigest.getInstance("SHA-256")
        val hashBytes = digest.digest(content.toByteArray(Charsets.UTF_8))
        return hashBytes.joinToString("") { "%02x".format(it) }
    }

    private fun buildSnapshotPayload(db: SupportSQLiteDatabase): String {
        return buildString {
            append("{\"snapshotVersion\":1,\"createdAt\":")
            append(System.currentTimeMillis())
            append(",\"tables\":{")
            tables.forEachIndexed { index, table ->
                if (index > 0) append(',')
                append('"').append(table).append("\":")
                append(dumpTableAsJson(db, table))
            }
            append("}}")
        }
    }

    private fun hasActiveWorkout(db: SupportSQLiteDatabase): Boolean {
        return db.query("SELECT 1 FROM entrenamientos WHERE completado = 0 LIMIT 1")
            .use { it.moveToFirst() }
    }

    private fun backupLocalBeforeRestore(localPayload: String) {
        runCatching {
            val dir = appContext.filesDir
            // Rotación: se conservan las 3 últimas copias (1 = la más reciente).
            File(dir, "backup_before_restore_3.json").delete()
            File(dir, "backup_before_restore_2.json").renameTo(File(dir, "backup_before_restore_3.json"))
            File(dir, "backup_before_restore_1.json").renameTo(File(dir, "backup_before_restore_2.json"))
            File(dir, "backup_before_restore_1.json").writeText(localPayload)
        }
    }

    // Un entrenamiento EN CURSO no se sube a la nube (decisión de producto: vive solo en el móvil).
    // Para quien no tiene entrenamiento activo el resultado es idéntico al anterior (mismo hash).
    // OJO con el ORDER BY id: sin él SQLite puede recorrer `series` por índice y devolver las
    // filas en otro orden, lo que cambiaría el JSON, el hash y forzaría una resubida completa.
    private fun snapshotQuery(tableName: String): String = when (tableName) {
        "entrenamientos" ->
            "SELECT * FROM entrenamientos WHERE completado = 1 ORDER BY id"
        "entrenamiento_ejercicio" ->
            "SELECT * FROM entrenamiento_ejercicio WHERE entrenamientoId IN " +
                    "(SELECT id FROM entrenamientos WHERE completado = 1) ORDER BY id"
        "series" ->
            "SELECT * FROM series WHERE entrenamientoEjercicioId IN " +
                    "(SELECT ee.id FROM entrenamiento_ejercicio ee " +
                    "JOIN entrenamientos e ON e.id = ee.entrenamientoId WHERE e.completado = 1) " +
                    "ORDER BY id"
        else -> "SELECT * FROM $tableName"
    }

    private fun dumpTableAsJson(db: SupportSQLiteDatabase, tableName: String): String {
        val cursor = db.query(snapshotQuery(tableName))
        cursor.use { c ->
            val columnNames = c.columnNames
            val builder = StringBuilder("[")
            var rowIndex = 0

            while (c.moveToNext()) {
                if (rowIndex > 0) builder.append(',')
                builder.append('{')

                columnNames.forEachIndexed { columnIndex, columnName ->
                    if (columnIndex > 0) builder.append(',')
                    builder.append('"').append(columnName).append("\":")
                    builder.append(readColumnAsJson(c, columnIndex))
                }

                builder.append('}')
                rowIndex++
            }

            builder.append(']')
            return builder.toString()
        }
    }

    private fun readColumnAsJson(
        cursor: android.database.Cursor,
        columnIndex: Int
    ): String {
        return when (cursor.getType(columnIndex)) {
            android.database.Cursor.FIELD_TYPE_NULL -> "null"
            android.database.Cursor.FIELD_TYPE_INTEGER -> cursor.getLong(columnIndex).toString()
            android.database.Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(columnIndex).toString()
            android.database.Cursor.FIELD_TYPE_BLOB -> {
                val bytes = cursor.getBlob(columnIndex)
                val encoded = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
                "\"$encoded\""
            }
            else -> "\"${escapeJson(cursor.getString(columnIndex))}\""
        }
    }

    private fun escapeJson(value: String?): String {
        if (value == null) return ""
        return value
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", "\\n")
            .replace("\r", "\\r")
            .replace("\t", "\\t")
    }

    private fun hasLocalData(db: SupportSQLiteDatabase): Boolean {
        return tables.any { table ->
            db.query("SELECT COUNT(*) FROM $table").use { cursor ->
                cursor.moveToFirst() && cursor.getLong(0) > 0L
            }
        }
    }

    private fun restoreSnapshot(db: SupportSQLiteDatabase, payload: String): Boolean {
        return runCatching {
            val tablesJson = JSONObject(payload).optJSONObject("tables") ?: return@runCatching false
            db.beginTransaction()
            try {
                tables.forEach { table ->
                    db.execSQL("DELETE FROM $table")
                    val rows = tablesJson.optJSONArray(table) ?: JSONArray()
                    for (index in 0 until rows.length()) {
                        val rowObject = rows.optJSONObject(index) ?: continue
                        val values = ContentValues()
                        val keys = rowObject.keys()
                        while (keys.hasNext()) {
                            val key = keys.next()
                            putJsonValue(values, key, rowObject.opt(key))
                        }
                        db.insert(table, SQLiteDatabase.CONFLICT_REPLACE, values)
                    }
                }
                db.setTransactionSuccessful()
                true
            } finally {
                db.endTransaction()
            }
        }.getOrElse { error ->
            Log.e("InitialCloudSync", "No se pudo restaurar snapshot", error)
            false
        }
    }

    private fun putJsonValue(values: ContentValues, key: String, rawValue: Any?) {
        when (rawValue) {
            null, JSONObject.NULL -> values.putNull(key)
            is Int -> values.put(key, rawValue)
            is Long -> values.put(key, rawValue)
            is Float -> values.put(key, rawValue)
            is Double -> values.put(key, rawValue)
            is Boolean -> values.put(key, if (rawValue) 1 else 0)
            else -> values.put(key, rawValue.toString())
        }
    }

    // Solo se sincroniza con el UID de Firebase Auth, que es lo que comprueban las reglas de
    // Firestore (request.auth.uid == userId). Antes, sin usuario de Firebase, se inventaba un id a
    // partir del email, que podía colisionar entre cuentas ("a.b@x" y "a_b@x" daban el mismo id).
    private fun resolveUserId(): String? {
        return runCatching { FirebaseAuth.getInstance().currentUser?.uid }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
    }
}

