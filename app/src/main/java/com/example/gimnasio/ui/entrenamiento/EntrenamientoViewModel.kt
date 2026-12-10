package com.example.gimnasio.ui.entrenamiento

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.gimnasio.data.GymDatabase
import com.example.gimnasio.data.entity.EntrenamientoEjercicioEntity
import com.example.gimnasio.data.entity.Musculo
import com.example.gimnasio.data.entity.SerieEntity
import com.example.gimnasio.data.model.EntrenamientoEjercicioConSeries
import com.example.gimnasio.data.sync.CloudSyncCoordinator
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import androidx.room.withTransaction

class EntrenamientoViewModel(
    application: Application,
    private val entrenamientoId: Long
) : AndroidViewModel(application) {

    private val database = GymDatabase.getDatabase(application)
    private val cloudSyncCoordinator = CloudSyncCoordinator(application)
    private val entrenamientoDao = database.entrenamientoDao()
    private val ejercicioDao = database.ejercicioDao()
    private val serieDao = database.serieDao()

    private val _validationErrorFlow = MutableSharedFlow<Pair<Long, String>>()
    val validationErrorFlow = _validationErrorFlow.asSharedFlow()

    val ejerciciosDelEntrenamiento =
        entrenamientoDao.getEjerciciosConSeries(entrenamientoId)

    val fechaInicio =
        entrenamientoDao.getFechaInicioFlow(entrenamientoId)

    private suspend fun sincronizarEstadoEjercicio(
        entrenamientoEjercicioId: Long
    ) {
        entrenamientoDao.recalcularCompletadoEjercicio(
            entrenamientoEjercicioId
        )
    }

    fun añadirSerie(entrenamientoEjercicioId: Long, esCardio: Boolean) {
        viewModelScope.launch {
            // Insertar la serie y recalcular el estado del ejercicio en UNA transacción: un único
            // re-emit de los Flow y el ejercicio nunca queda con un estado desfasado.
            database.withTransaction {
                if (esCardio) {
                    serieDao.insert(
                        SerieEntity(
                            entrenamientoEjercicioId = entrenamientoEjercicioId,
                            tiempo = 0,
                            intensidad = 0
                        )
                    )
                } else {
                    serieDao.insert(
                        SerieEntity(
                            entrenamientoEjercicioId = entrenamientoEjercicioId,
                            peso = 0f,
                            repeticiones = 0
                        )
                    )
                }

                sincronizarEstadoEjercicio(entrenamientoEjercicioId)
            }
        }
    }

    fun actualizarPesoSerie(serieId: Long, peso: Float) {
        viewModelScope.launch { entrenamientoDao.updatePesoSerie(serieId, peso) }
    }

    fun actualizarRepsSerie(serieId: Long, reps: Int) {
        viewModelScope.launch { entrenamientoDao.updateRepsSerie(serieId, reps) }
    }

    fun actualizarTiempoSerie(idSerie: Long, tiempo: Int) {
        viewModelScope.launch {
            serieDao.actualizarTiempo(idSerie, tiempo)
        }
    }

    fun actualizarIntensidadSerie(idSerie: Long, intensidad: Int) {
        viewModelScope.launch {
            serieDao.actualizarIntensidad(idSerie, intensidad)
        }
    }

    fun eliminarSerie(serieId: Long) {
        viewModelScope.launch {
            database.withTransaction {
                val entrenamientoEjercicioId = entrenamientoDao
                    .getEntrenamientoEjercicioIdBySerieId(serieId)

                entrenamientoDao.deleteSerie(serieId)

                if (entrenamientoEjercicioId != null) {
                    sincronizarEstadoEjercicio(entrenamientoEjercicioId)
                }
            }
        }
    }

    fun eliminarEjercicio(entrenamientoEjercicioId: Long) {
        viewModelScope.launch {
            entrenamientoDao.deleteEjercicioDeEntrenamiento(entrenamientoEjercicioId)
        }
    }

    fun añadirEjercicioAlEntrenamiento(ejercicioId: Long) {
        viewModelScope.launch {
            // Todo en UNA transacción, incluida la lectura del orden máximo: antes dos toques
            // rápidos podían leer el mismo máximo y dejar dos ejercicios con el mismo orden.
            database.withTransaction {
                val nuevoOrden = (entrenamientoDao.getMaxOrden(entrenamientoId) ?: -1) + 1

                val esCardio = ejercicioDao
                    .getById(ejercicioId)
                    ?.musculos
                    ?.contains(Musculo.CARDIO) == true

                val entrenamientoEjercicioId = entrenamientoDao.insertEjercicioDeEntrenamiento(
                    EntrenamientoEjercicioEntity(
                        entrenamientoId = entrenamientoId,
                        ejercicioId = ejercicioId,
                        orden = nuevoOrden
                    )
                )

                val serieInicial = if (esCardio) {
                    SerieEntity(
                        entrenamientoEjercicioId = entrenamientoEjercicioId,
                        tiempo = 0,
                        intensidad = 0
                    )
                } else {
                    SerieEntity(
                        entrenamientoEjercicioId = entrenamientoEjercicioId,
                        peso = 0f,
                        repeticiones = 0
                    )
                }

                serieDao.insert(serieInicial)
                sincronizarEstadoEjercicio(entrenamientoEjercicioId)
            }
        }
    }

    fun moverEjercicio(
        actual: EntrenamientoEjercicioConSeries,
        otro: EntrenamientoEjercicioConSeries
    ) {
        viewModelScope.launch {
            // El intercambio de orden es atómico: o se hacen las dos escrituras o ninguna.
            database.withTransaction {
                entrenamientoDao.updateOrden(actual.entrenamientoEjercicio.id, otro.entrenamientoEjercicio.orden)
                entrenamientoDao.updateOrden(otro.entrenamientoEjercicio.id, actual.entrenamientoEjercicio.orden)
            }
        }
    }

    fun marcarSerieCompletada(
        serieId: Long,
        completada: Boolean,
        esCardio: Boolean,
        peso: Float?,
        reps: Int?,
        tiempo: Int?,
        intensidad: Int?
    ) {
        viewModelScope.launch {

            // Mantener la validación actual
            if (completada) {
                val esValida = if (esCardio) {
                    (tiempo ?: 0) > 0 && (intensidad ?: 0) > 0
                } else {
                    (peso ?: 0f) > 0f && (reps ?: 0) > 0
                }

                if (!esValida) {
                    val entrenamientoEjercicioId = entrenamientoDao
                        .getEntrenamientoEjercicioIdBySerieId(serieId)
                        ?: return@launch

                    val errorMsg = if (esCardio) {
                        "Min e Intensidad deben ser > 0"
                    } else {
                        "Kg y Reps deben ser > 0"
                    }

                    _validationErrorFlow.emit(
                        entrenamientoEjercicioId to errorMsg
                    )
                    return@launch
                }
            }

            // Obtener el ejercicio al que pertenece la serie
            val entrenamientoEjercicioId = entrenamientoDao
                .getEntrenamientoEjercicioIdBySerieId(serieId)
                ?: return@launch

            // Actualizar el estado de la serie y del ejercicio
            // dentro de una única transacción
            database.withTransaction {

                entrenamientoDao.updateSerieCompletada(
                    serieId,
                    completada
                )

                entrenamientoDao.recalcularCompletadoEjercicio(
                    entrenamientoEjercicioId
                )
            }
        }
    }

    fun cancelarEntrenamiento(onCancelado: () -> Unit) {
        viewModelScope.launch {
            // Un entrenamiento en curso no se sincroniza con la nube: no hay nada que subir.
            entrenamientoDao.deleteEntrenamiento(entrenamientoId)
            onCancelado()
        }
    }

    fun finalizarEntrenamiento(
        onFinalizado: () -> Unit,
        onEjerciciosSinSeries: (List<String>) -> Unit = {},
        onSinEjercicios: () -> Unit = {}
    ) {
        viewModelScope.launch {

            // Comprobar el estado más reciente de los ejercicios y sus series
            val ejercicios = ejerciciosDelEntrenamiento.first()

            // Impedir finalizar un entrenamiento sin ejercicios
            if (ejercicios.isEmpty()) {
                onSinEjercicios()
                return@launch
            }

            // Comprobar si algún ejercicio no tiene ninguna serie
            val ejerciciosSinSeries = ejercicios
                .filter { it.series.isEmpty() }
                .map { it.ejercicio.nombre }

            // Si hay ejercicios sin series, impedir la finalización
            if (ejerciciosSinSeries.isNotEmpty()) {
                onEjerciciosSinSeries(ejerciciosSinSeries)
                return@launch
            }

            // Finalización normal: estado + nombre numerado en UNA transacción. Antes eran 4
            // escrituras sueltas: el entrenamiento aparecía en el histórico con el nombre antiguo
            // y, si la app moría en medio, se quedaba sin numerar. Además, un único re-emit.
            database.withTransaction {
                val rutinaId = entrenamientoDao.getRutinaIdByEntrenamientoId(entrenamientoId)

                entrenamientoDao.marcarComoCompletado(
                    entrenamientoId,
                    System.currentTimeMillis()
                )

                if (rutinaId != null) {
                    val nombreRutina = entrenamientoDao.getNombreRutinaById(rutinaId)
                        ?: "Entrenamiento"

                    val numeroEntrenamiento =
                        entrenamientoDao.countCompletadosByRutinaId(rutinaId)

                    entrenamientoDao.renombrarEntrenamiento(
                        entrenamientoId,
                        "${nombreRutina.trim()} -> $numeroEntrenamiento"
                    )
                }
            }

            // La subida arranca ya pero en segundo plano: el usuario no espera a la red.
            cloudSyncCoordinator.requestSyncNow()
            onFinalizado()
        }
    }
}
