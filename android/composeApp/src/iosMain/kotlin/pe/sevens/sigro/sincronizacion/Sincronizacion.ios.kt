@file:OptIn(ExperimentalForeignApi::class)

package pe.sevens.sigro.sincronizacion

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.koin.mp.KoinPlatformTools
import pe.sevens.sigro.dominio.ProgramadorSincronizacion
import pe.sevens.sigro.dominio.RepositorioRegistros
import pe.sevens.sigro.dominio.RepositorioSalidas
import pe.sevens.sigro.dominio.casosdeuso.SincronizarCola
import platform.BackgroundTasks.BGAppRefreshTask
import platform.BackgroundTasks.BGAppRefreshTaskRequest
import platform.BackgroundTasks.BGTaskScheduler
import platform.Foundation.NSDate
import platform.Foundation.dateWithTimeIntervalSinceNow

/**
 * HU-38 en iOS: envía la cola al registrar, al abrir la app, con «Enviar ahora» y, en segundo plano, con una tarea
 * BGAppRefreshTask. iOS decide cuándo correrla (según uso, batería y señal): no garantiza el momento como
 * WorkManager en Android; por eso también se intenta en cada registro y al volver a la app (ADR-08).
 * El identificador va en BGTaskSchedulerPermittedIdentifiers del Info.plist (iosApp/iosApp/Info.plist).
 *
 * OJO: escrito sin Mac. Compilarlo en una Mac antes de darlo por bueno.
 */
class ProgramadorIos(
    private val salidas: RepositorioSalidas,
    private val registros: RepositorioRegistros,
) : ProgramadorSincronizacion {
    override fun programar() {
        ambito.launch { SincronizarCola(salidas, registros)() }
        programarTareaDeFondo() // si no hay señal ahora, que lo intente iOS más tarde
    }
}

const val TAREA_ENVIO = "pe.sevens.sigro.enviar"
private val ambito = CoroutineScope(SupervisorJob() + Dispatchers.Default)

/** Se llama UNA vez al arrancar, desde iOSApp.swift (antes de que termine de abrir la app, como exige iOS). */
fun registrarTareaDeFondo() {
    BGTaskScheduler.sharedScheduler.registerForTaskWithIdentifier(TAREA_ENVIO, usingQueue = null) { tarea ->
        val t = tarea as? BGAppRefreshTask ?: return@registerForTaskWithIdentifier
        programarTareaDeFondo() // la siguiente
        val koin = KoinPlatformTools.defaultContext().get()
        val trabajo = ambito.launch {
            val ok = runCatching { SincronizarCola(koin.get<RepositorioSalidas>(), koin.get<RepositorioRegistros>())() }.isSuccess
            t.setTaskCompletedWithSuccess(ok)
        }
        t.expirationHandler = { trabajo.cancel(); t.setTaskCompletedWithSuccess(false) }
    }
}

/** Pide a iOS que despierte la app dentro de ~15 minutos para enviar lo pendiente. */
fun programarTareaDeFondo() {
    val pedido = BGAppRefreshTaskRequest(identifier = TAREA_ENVIO)
    pedido.earliestBeginDate = NSDate.dateWithTimeIntervalSinceNow(15.0 * 60)
    runCatching { BGTaskScheduler.sharedScheduler.submitTaskRequest(pedido, error = null) }
}
