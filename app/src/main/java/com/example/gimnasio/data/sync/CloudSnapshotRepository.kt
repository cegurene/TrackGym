package com.example.gimnasio.data.sync

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.gimnasio.data.auth.awaitResult
import com.google.firebase.FirebaseApp
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.flow.first

private val Context.cloudSnapshotStore by preferencesDataStore(name = "cloud_snapshot_store")

interface CloudSnapshotRepository {
    suspend fun saveSnapshot(userId: String, payload: String)
    suspend fun getSnapshot(userId: String): String?
}

class LocalCloudSnapshotRepository(
    private val context: Context
) : CloudSnapshotRepository {
    override suspend fun saveSnapshot(userId: String, payload: String) {
        val key = stringPreferencesKey("snapshot_${userId}")
        context.cloudSnapshotStore.edit { prefs ->
            prefs[key] = payload
        }
    }

    override suspend fun getSnapshot(userId: String): String? {
        val key = stringPreferencesKey("snapshot_${userId}")
        return context.cloudSnapshotStore.data.first()[key]
    }
}

class FirebaseCloudSnapshotRepository(
    private val context: Context
) : CloudSnapshotRepository {
    private val snapshotsCollection = "user_snapshots"

    override suspend fun saveSnapshot(userId: String, payload: String) {
        if (FirebaseApp.getApps(context).isEmpty()) return
        FirebaseFirestore.getInstance()
            .collection(snapshotsCollection)
            .document(userId)
            .set(
                mapOf(
                    "payload" to payload,
                    "updatedAt" to System.currentTimeMillis()
                )
            )
            .awaitResult()
    }

    override suspend fun getSnapshot(userId: String): String? {
        if (FirebaseApp.getApps(context).isEmpty()) return null
        val document = FirebaseFirestore.getInstance()
            .collection(snapshotsCollection)
            .document(userId)
            .get()
            .awaitResult()
        return document.getString("payload")
    }
}

class HybridCloudSnapshotRepository(
    context: Context
) : CloudSnapshotRepository {
    private val localRepository = LocalCloudSnapshotRepository(context)
    private val firebaseRepository = FirebaseCloudSnapshotRepository(context)

    override suspend fun saveSnapshot(userId: String, payload: String) {
        val remoteSaved = runCatching {
            firebaseRepository.saveSnapshot(userId, payload)
        }.isSuccess

        if (!remoteSaved) {
            localRepository.saveSnapshot(userId, payload)
            // Avisar del fallo. Si no, syncIfNeeded da la subida por buena, avanza el hash de
            // "última sincronización" y en la siguiente sincronización restaura el remoto
            // (antiguo) por encima de los datos locales: se perdería lo último guardado.
            throw IllegalStateException("No se pudo guardar el snapshot en Firestore")
        }
    }

    override suspend fun getSnapshot(userId: String): String? {
        val remoteResult = runCatching {
            firebaseRepository.getSnapshot(userId)
        }
        val remotePayload = remoteResult.getOrNull()

        if (!remotePayload.isNullOrBlank()) {
            localRepository.saveSnapshot(userId, remotePayload)
            return remotePayload
        }

        val localCopy = localRepository.getSnapshot(userId)

        // Si la lectura FALLÓ (no es que no exista el documento) y no hay copia local, no sabemos
        // qué hay en la nube. Devolver null significaría "no hay datos remotos" y la
        // sincronización podría subir lo local por encima de la copia de la nube.
        if (remoteResult.isFailure && localCopy.isNullOrBlank()) {
            throw remoteResult.exceptionOrNull()
                ?: IllegalStateException("No se pudo leer el snapshot de Firestore")
        }

        return localCopy
    }
}

