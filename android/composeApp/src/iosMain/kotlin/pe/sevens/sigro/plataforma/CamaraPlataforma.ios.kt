@file:OptIn(ExperimentalForeignApi::class)

package pe.sevens.sigro.plataforma

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.suspendCancellableCoroutine
import pe.sevens.sigro.dominio.Camara
import pe.sevens.sigro.dominio.PermisoCamara
import pe.sevens.sigro.dominio.ResultadoFoto
import platform.AVFoundation.AVAuthorizationStatusAuthorized
import platform.AVFoundation.AVAuthorizationStatusNotDetermined
import platform.AVFoundation.AVCaptureDevice
import platform.AVFoundation.AVMediaTypeVideo
import platform.AVFoundation.authorizationStatusForMediaType
import platform.AVFoundation.requestAccessForMediaType
import platform.Foundation.NSDocumentDirectory
import platform.Foundation.NSFileManager
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSURL
import platform.Foundation.NSUserDomainMask
import platform.Foundation.writeToFile
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationOpenSettingsURLString
import platform.UIKit.UIImage
import platform.UIKit.UIImageJPEGRepresentation
import platform.UIKit.UIImagePickerController
import platform.UIKit.UIImagePickerControllerDelegateProtocol
import platform.UIKit.UIImagePickerControllerOriginalImage
import platform.UIKit.UIImagePickerControllerSourceType
import platform.UIKit.UINavigationControllerDelegateProtocol
import platform.UIKit.UIViewController
import platform.darwin.NSObject
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import kotlin.coroutines.resume

/**
 * iOS: permiso de cámara con AVFoundation y la cámara del sistema (UIImagePickerController) para la foto de la guía.
 * El texto que ve la persona al pedir el permiso es NSCameraUsageDescription del Info.plist (iosApp/iosApp/Info.plist):
 * sin esa clave, iOS cierra la app al pedir la cámara.
 *
 * Diferencia con Android: iOS pregunta UNA sola vez. Si la persona dice que no, ya no se vuelve a mostrar el
 * diálogo: solo se activa desde Ajustes (por eso «negado» es siempre [PermisoCamara.DENEGADO_PARA_SIEMPRE]).
 *
 * OJO: escrito sin Mac (Kotlin/Native para iOS solo compila en macOS). Compilarlo en una Mac antes de darlo por bueno.
 */
@Composable
actual fun rememberCamara(): Camara = remember { CamaraIos() }

class CamaraIos : Camara {
    private val video = requireNotNull(AVMediaTypeVideo)

    override fun permiso(): PermisoCamara {
        // el simulador no tiene cámara: se dice «no disponible» en vez de pedir un permiso que no sirve
        if (!UIImagePickerController.isSourceTypeAvailable(UIImagePickerControllerSourceType.UIImagePickerControllerSourceTypeCamera)) {
            return PermisoCamara.NO_DISPONIBLE
        }
        return when (AVCaptureDevice.authorizationStatusForMediaType(video)) {
            AVAuthorizationStatusAuthorized -> PermisoCamara.CONCEDIDO
            AVAuthorizationStatusNotDetermined -> PermisoCamara.SIN_PREGUNTAR
            else -> PermisoCamara.DENEGADO_PARA_SIEMPRE // denegado o restringido (control parental, MDM)
        }
    }

    override suspend fun pedirPermiso(): PermisoCamara {
        if (permiso() != PermisoCamara.SIN_PREGUNTAR) return permiso()
        suspendCancellableCoroutine { cont -> AVCaptureDevice.requestAccessForMediaType(video) { ok -> cont.resume(ok) } }
        return permiso()
    }

    override suspend fun tomarFoto(nombre: String): ResultadoFoto {
        val p = pedirPermiso()
        if (p != PermisoCamara.CONCEDIDO) return ResultadoFoto.SinPermiso(p)
        val imagen = suspendCancellableCoroutine<UIImage?> { cont ->
            dispatch_async(dispatch_get_main_queue()) {
                val selector = UIImagePickerController()
                selector.sourceType = UIImagePickerControllerSourceType.UIImagePickerControllerSourceTypeCamera
                val delegado = DelegadoFoto { cont.resume(it) }
                retenidos += delegado // el delegado es débil en UIKit: se retiene hasta que responda
                selector.delegate = delegado
                val arriba = pantallaDeArriba()
                if (arriba == null) { retenidos -= delegado; cont.resume(null) } else arriba.presentViewController(selector, animated = true, completion = null)
            }
        } ?: return ResultadoFoto.Cancelada
        val datos = UIImageJPEGRepresentation(imagen, 0.8) ?: return ResultadoFoto.Cancelada
        val carpeta = carpetaFotos()
        val ruta = "$carpeta/$nombre.jpg"
        return if (datos.writeToFile(ruta, atomically = true)) ResultadoFoto.Tomada(ruta) else ResultadoFoto.Cancelada
    }

    override fun abrirAjustes() {
        val url = NSURL.URLWithString(UIApplicationOpenSettingsURLString) ?: return
        UIApplication.sharedApplication.openURL(url, options = emptyMap<Any?, Any>(), completionHandler = null)
    }

    private fun carpetaFotos(): String {
        val docs = NSSearchPathForDirectoriesInDomains(NSDocumentDirectory, NSUserDomainMask, true).first() as String
        val carpeta = "$docs/fotos"
        NSFileManager.defaultManager.createDirectoryAtPath(carpeta, withIntermediateDirectories = true, attributes = null, error = null)
        return carpeta
    }

    private inner class DelegadoFoto(private val alTerminar: (UIImage?) -> Unit) : NSObject(),
        UIImagePickerControllerDelegateProtocol, UINavigationControllerDelegateProtocol {
        override fun imagePickerController(picker: UIImagePickerController, didFinishPickingMediaWithInfo: Map<Any?, *>) {
            val imagen = didFinishPickingMediaWithInfo[UIImagePickerControllerOriginalImage] as? UIImage
            picker.dismissViewControllerAnimated(true, completion = null)
            retenidos -= this; alTerminar(imagen)
        }

        override fun imagePickerControllerDidCancel(picker: UIImagePickerController) {
            picker.dismissViewControllerAnimated(true, completion = null)
            retenidos -= this; alTerminar(null)
        }
    }

    private val retenidos = mutableListOf<NSObject>()
}

/** La pantalla que está encima de todo (Compose vive dentro de un UIViewController). */
internal fun pantallaDeArriba(): UIViewController? {
    var vc = UIApplication.sharedApplication.keyWindow?.rootViewController
    while (vc?.presentedViewController != null) vc = vc.presentedViewController
    return vc
}
