package com.example.gimnasio.data.sync

import android.content.Context
import com.example.gimnasio.data.preferences.AccountPreferencesRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch

@OptIn(FlowPreview::class)
class CloudSyncCoordinator(context: Context) {
    // applicationContext: el coordinador se crea en muchos ViewModels y no debe retener Activities.
    private val appContext = context.applicationContext
    private val accountPreferencesRepository = AccountPreferencesRepository(appContext)
    private val syncService = InitialCloudSyncService(
        context = appContext,
        accountPreferencesRepository = accountPreferencesRepository
    )

    /**
     * Sincroniza ahora y ESPERA a que termine. Solo para casos en los que el flujo depende del
     * resultado (login / onboarding). El trabajo pesado va fuera del hilo principal.
     */
    suspend fun syncNow() {
        val session = accountPreferencesRepository.accountSessionFlow.first()
        syncService.syncIfNeeded(session)
    }

    /**
     * Pide una sincronización SIN esperar: vuelve al instante y no bloquea la UI.
     *
     * Varias peticiones seguidas (de cualquier ViewModel) se agrupan en una sola sincronización
     * que se lanza cuando pasan SYNC_DEBOUNCE_MS sin nuevas peticiones. Si llega una petición
     * mientras hay una sincronización en curso, se hará otra justo después (no se pierde ningún
     * cambio), pero nunca dos a la vez.
     */
    fun requestSync() {
        syncAction = { syncNow() }
        syncRequests.trySend(Unit)
    }

    /**
     * Como requestSync(), pero sin esperar a agrupar: la sincronización arranca ya, en segundo
     * plano, y esta función vuelve al instante. Para hechos puntuales importantes, como finalizar
     * un entrenamiento. Sigue yendo de una en una gracias al Mutex del servicio.
     */
    fun requestSyncNow() {
        syncScope.launch {
            // Nada de lo que falle aquí debe llegar al manejador de excepciones no capturadas.
            runCatching { syncNow() }
        }
    }

    private companion object {
        const val SYNC_DEBOUNCE_MS = 3_000L

        // Ámbito de toda la app: las sincronizaciones sobreviven a los ViewModels que las piden.
        val syncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        // CONFLATED: da igual cuántas peticiones lleguen, solo importa que haya alguna pendiente.
        val syncRequests = Channel<Unit>(Channel.CONFLATED)

        @Volatile
        var syncAction: (suspend () -> Unit)? = null

        init {
            // Un único consumidor para la vía agrupada: el collect es secuencial, así que
            // nunca hay dos sincronizaciones por esta vía al mismo tiempo.
            syncScope.launch {
                syncRequests.receiveAsFlow()
                    .debounce(SYNC_DEBOUNCE_MS)
                    .collect {
                        // Un fallo de red no debe matar al consumidor; se reintentará en la
                        // siguiente petición o en el próximo arranque.
                        runCatching { syncAction?.invoke() }
                    }
            }
        }
    }
}