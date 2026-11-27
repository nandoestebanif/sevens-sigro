@file:OptIn(ExperimentalForeignApi::class)

package pe.sevens.sigro.plataforma

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.UIKitView
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.readValue
import platform.AVFoundation.AVCaptureConnection
import platform.AVFoundation.AVCaptureDevice
import platform.AVFoundation.AVCaptureDeviceInput
import platform.AVFoundation.AVCaptureMetadataOutput
import platform.AVFoundation.AVCaptureMetadataOutputObjectsDelegateProtocol
import platform.AVFoundation.AVCaptureOutput
import platform.AVFoundation.AVCaptureSession
import platform.AVFoundation.AVCaptureVideoPreviewLayer
import platform.AVFoundation.AVLayerVideoGravityResizeAspectFill
import platform.AVFoundation.AVMediaTypeVideo
import platform.AVFoundation.AVMetadataMachineReadableCodeObject
import platform.AVFoundation.AVMetadataObjectTypeQRCode
import platform.CoreGraphics.CGRectZero
import platform.UIKit.UIView
import platform.darwin.DISPATCH_QUEUE_PRIORITY_DEFAULT
import platform.darwin.NSObject
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_global_queue
import platform.darwin.dispatch_get_main_queue

/**
 * iOS: lector de QR con AVFoundation (AVCaptureSession + AVCaptureMetadataOutput). Es el detector de códigos del
 * propio iOS: lee sin señal, no agrega librerías ni envía datos a nadie. Solo busca QR, igual que ZXing en Android.
 * El permiso de cámara lo resuelve la pantalla antes de mostrarlo (CamaraIos).
 *
 * OJO: escrito sin Mac. Compilarlo en una Mac antes de darlo por bueno.
 */
@Composable
actual fun LectorQr(modifier: Modifier, alLeer: (String) -> Unit) {
    val alLeerAhora by rememberUpdatedState(alLeer)
    val lector = remember { LectorAv { alLeerAhora(it) } }
    // al salir de la pantalla se apaga la cámara (el punto verde de iOS desaparece)
    DisposableEffect(lector) {
        lector.encender()
        onDispose { lector.apagar() }
    }
    UIKitView(factory = { lector.vista }, modifier = modifier)
}

actual val lectorQrDisponible: Boolean = true

private class LectorAv(alLeer: (String) -> Unit) {
    private val sesion = AVCaptureSession()
    private val capa = AVCaptureVideoPreviewLayer(session = sesion).apply { videoGravity = AVLayerVideoGravityResizeAspectFill }
    private val delegado = DelegadoQr(alLeer) // se guarda aquí: AVFoundation lo retiene débil
    private var lista = false
    val vista: UIView = VistaCamara(capa)

    fun encender() {
        if (!lista) lista = configurar()
        if (!lista) return
        // startRunning bloquea: fuera del hilo principal, como pide Apple
        dispatch_async(dispatch_get_global_queue(DISPATCH_QUEUE_PRIORITY_DEFAULT.toLong(), 0u)) { sesion.startRunning() }
    }

    fun apagar() {
        dispatch_async(dispatch_get_global_queue(DISPATCH_QUEUE_PRIORITY_DEFAULT.toLong(), 0u)) { sesion.stopRunning() }
    }

    private fun configurar(): Boolean {
        val camara = AVCaptureDevice.defaultDeviceWithMediaType(requireNotNull(AVMediaTypeVideo)) ?: return false // simulador
        val entrada = AVCaptureDeviceInput.deviceInputWithDevice(camara, error = null) as? AVCaptureDeviceInput ?: return false
        val salida = AVCaptureMetadataOutput()
        sesion.beginConfiguration()
        if (!sesion.canAddInput(entrada) || !sesion.canAddOutput(salida)) { sesion.commitConfiguration(); return false }
        sesion.addInput(entrada)
        sesion.addOutput(salida)
        // los tipos se fijan DESPUÉS de agregar la salida a la sesión (antes, iOS no ofrece ninguno)
        salida.setMetadataObjectsDelegate(delegado, queue = dispatch_get_main_queue())
        salida.metadataObjectTypes = listOf(AVMetadataObjectTypeQRCode)
        sesion.commitConfiguration()
        return true
    }
}

/** La vista previa ocupa toda la vista de Compose, también al girar o cambiar de tamaño. */
private class VistaCamara(private val capa: AVCaptureVideoPreviewLayer) : UIView(frame = CGRectZero.readValue()) {
    init { layer.addSublayer(capa) }

    override fun layoutSubviews() {
        super.layoutSubviews()
        capa.frame = bounds
    }
}

/** Entrega el texto del primer QR que ve; la pantalla decide si lo usa (el mismo parser que Android: QrFactura). */
private class DelegadoQr(private val alLeer: (String) -> Unit) : NSObject(), AVCaptureMetadataOutputObjectsDelegateProtocol {
    override fun captureOutput(output: AVCaptureOutput, didOutputMetadataObjects: List<*>, fromConnection: AVCaptureConnection) {
        didOutputMetadataObjects.filterIsInstance<AVMetadataMachineReadableCodeObject>()
            .firstNotNullOfOrNull { it.stringValue }
            ?.let(alLeer)
    }
}
