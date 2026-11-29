package pe.sevens.sigro.plataforma

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.UIKit.UIApplicationDidEnterBackgroundNotification
import platform.UIKit.UIApplicationWillEnterForegroundNotification

/**
 * iOS: el candado de la huella cuenta el tiempo fuera de la app con las notificaciones del sistema
 * (pasó a segundo plano / vuelve al frente), lo mismo que ON_STOP / ON_START en Android.
 */
@Composable
actual fun CicloDeVida(alSalir: () -> Unit, alVolver: () -> Unit) {
    val salir by rememberUpdatedState(alSalir)
    val volver by rememberUpdatedState(alVolver)
    DisposableEffect(Unit) {
        val centro = NSNotificationCenter.defaultCenter
        val alFondo = centro.addObserverForName(UIApplicationDidEnterBackgroundNotification, null, NSOperationQueue.mainQueue) { _ -> salir() }
        val alFrente = centro.addObserverForName(UIApplicationWillEnterForegroundNotification, null, NSOperationQueue.mainQueue) { _ -> volver() }
        onDispose {
            centro.removeObserver(alFondo)
            centro.removeObserver(alFrente)
        }
    }
}
