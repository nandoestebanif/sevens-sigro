@file:OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)

package pe.sevens.sigro.plataforma

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import pe.sevens.sigro.dominio.Biometria
import pe.sevens.sigro.dominio.DisponibilidadHuella
import pe.sevens.sigro.dominio.ResultadoHuella
import pe.sevens.sigro.dominio.ResultadoSecreto
import platform.CoreFoundation.CFDictionaryAddValue
import platform.CoreFoundation.CFDictionaryCreateMutable
import platform.CoreFoundation.CFMutableDictionaryRef
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.CFStringRef
import platform.CoreFoundation.CFTypeRef
import platform.CoreFoundation.CFTypeRefVar
import platform.CoreFoundation.kCFBooleanTrue
import platform.CoreFoundation.kCFTypeDictionaryKeyCallBacks
import platform.CoreFoundation.kCFTypeDictionaryValueCallBacks
import platform.Foundation.CFBridgingRelease
import platform.Foundation.CFBridgingRetain
import platform.Foundation.NSData
import platform.Foundation.NSError
import platform.Foundation.NSString
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.NSUserDefaults
import platform.Foundation.base64EncodedStringWithOptions
import platform.Foundation.create
import platform.Foundation.dataUsingEncoding
import platform.LocalAuthentication.LAContext
import platform.LocalAuthentication.LAPolicyDeviceOwnerAuthentication
import platform.LocalAuthentication.LAPolicyDeviceOwnerAuthenticationWithBiometrics
import platform.Security.SecAccessControlCreateWithFlags
import platform.Security.SecItemAdd
import platform.Security.SecItemCopyMatching
import platform.Security.SecItemDelete
import platform.Security.errSecSuccess
import platform.Security.kSecAccessControlBiometryCurrentSet
import platform.Security.kSecAttrAccessControl
import platform.Security.kSecAttrAccessibleWhenPasscodeSetThisDeviceOnly
import platform.Security.kSecAttrAccount
import platform.Security.kSecAttrService
import platform.Security.kSecClass
import platform.Security.kSecClassGenericPassword
import platform.Security.kSecMatchLimit
import platform.Security.kSecMatchLimitOne
import platform.Security.kSecReturnData
import platform.Security.kSecUseOperationPrompt
import platform.Security.kSecValueData
import kotlin.coroutines.resume

/**
 * iOS: Face ID / Touch ID con LocalAuthentication, el equivalente de BiometricPrompt + Keystore de Android.
 *
 * - Candado ([verificar]): LAContext con «dueño del celular» (Face ID, Touch ID o el código del iPhone, como el
 *   PIN/patrón de Android).
 * - Contraseña para volver a entrar ([cifrar]/[descifrar]): se guarda en el Keychain con un control de acceso
 *   `biometryCurrentSet`: solo se abre con la biometría ACTUAL del iPhone. Si se registra otra cara o huella, iOS la
 *   invalida sola: lo mismo que la llave del Keystore de Android con setInvalidatedByBiometricEnrollment.
 *   Como en Android, la contraseña nunca queda en texto plano; el «sobre» que guarda la app es solo una marca.
 * - Huella nueva: se compara `evaluatedPolicyDomainState` (cambia cuando cambian las huellas/caras registradas).
 *
 * El texto de Face ID es NSFaceIDUsageDescription del Info.plist: sin esa clave, iOS cierra la app al pedirlo.
 * OJO: escrito sin Mac (Kotlin/Native para iOS solo compila en macOS). Compilarlo en una Mac antes de darlo por bueno.
 */
@Composable
actual fun rememberBiometria(): Biometria = remember { BiometriaIos() }

class BiometriaIos(private val servicio: String = "pe.sevens.sigro.huella") : Biometria {
    private val prefs = NSUserDefaults.standardUserDefaults

    override fun disponibilidad(): DisponibilidadHuella = memScoped {
        val error = alloc<ObjCObjectVar<NSError?>>()
        if (LAContext().canEvaluatePolicy(LAPolicyDeviceOwnerAuthenticationWithBiometrics, error.ptr)) return@memScoped DisponibilidadHuella.DISPONIBLE
        when (error.value?.code) {
            SIN_BIOMETRIA_REGISTRADA, SIN_CODIGO -> DisponibilidadHuella.SIN_REGISTRAR
            else -> DisponibilidadHuella.NO_DISPONIBLE
        }
    }

    override fun guardaClaves(): Boolean = disponibilidad() == DisponibilidadHuella.DISPONIBLE

    // ── candado ──────────────────────────────────────────────────────────────────────────────
    override suspend fun verificar(titulo: String, detalle: String): ResultadoHuella {
        val contexto = LAContext().apply { localizedCancelTitle = "Cancelar" }
        return when (val r = evaluar(contexto, LAPolicyDeviceOwnerAuthentication, detalle)) {
            null -> if (cambioLaBiometria(contexto, ESTADO_CANDADO)) { olvidar(); ResultadoHuella.HuellaNueva } else ResultadoHuella.Ok
            CANCELADA -> ResultadoHuella.Cancelada
            else -> ResultadoHuella.Fallo(mensaje(r ?: FALLO))
        }
    }

    override fun olvidar() = prefs.removeObjectForKey(ESTADO_CANDADO)

    // ── contraseña para entrar después de cerrar sesión ──────────────────────────────────────
    override suspend fun cifrar(titulo: String, detalle: String, secreto: String): ResultadoSecreto {
        if (!guardaClaves()) return ResultadoSecreto.NoSoportado
        // se confirma con Face ID / Touch ID antes de guardar, como en Android
        val contexto = LAContext().apply { localizedCancelTitle = "Cancelar" }
        when (val r = evaluar(contexto, LAPolicyDeviceOwnerAuthenticationWithBiometrics, detalle)) {
            null -> Unit
            CANCELADA -> return ResultadoSecreto.Cancelada
            else -> return ResultadoSecreto.Fallo(mensaje(r ?: FALLO))
        }
        olvidarClave() // cada activación estrena el elemento del Keychain: el anterior (de otra cuenta) no sirve más
        val guardado = withContext(Dispatchers.Default) { guardarEnLlavero(secreto) }
        if (!guardado) return ResultadoSecreto.NoSoportado
        recordarEstado(contexto, ESTADO_CLAVE)
        return ResultadoSecreto.Ok(SOBRE)
    }

    override suspend fun descifrar(titulo: String, detalle: String, sobre: String): ResultadoSecreto {
        val contexto = LAContext()
        if (cambioLaBiometria(contexto, ESTADO_CLAVE)) { olvidarClave(); return ResultadoSecreto.HuellaNueva }
        // SecItemCopyMatching muestra Face ID y bloquea el hilo hasta que responda: fuera del hilo principal
        return withContext(Dispatchers.Default) { leerDelLlavero(detalle) }
    }

    override fun olvidarClave() {
        conConsulta { SecItemDelete(it) }
        prefs.removeObjectForKey(ESTADO_CLAVE)
    }

    // ── piezas ───────────────────────────────────────────────────────────────────────────────
    /** `null` si pasó; si no, el código de LAError. */
    private suspend fun evaluar(contexto: LAContext, politica: Long, motivo: String): Long? = suspendCancellableCoroutine { cont ->
        contexto.evaluatePolicy(politica, localizedReason = motivo) { ok, error ->
            val codigo = error?.code ?: FALLO
            // cancelar el usuario (-2), el sistema (-4, p. ej. llamada) o la app (-9) no es un error
            cont.resume(if (ok) null else if (codigo == -4L || codigo == -9L) CANCELADA else codigo)
        }
    }

    private fun guardarEnLlavero(secreto: String): Boolean {
        @Suppress("CAST_NEVER_SUCCEEDS")
        val datos = (secreto as NSString).dataUsingEncoding(NSUTF8StringEncoding) ?: return false
        val acceso = SecAccessControlCreateWithFlags(null, kSecAttrAccessibleWhenPasscodeSetThisDeviceOnly, kSecAccessControlBiometryCurrentSet, null)
            ?: return false
        val refDatos = CFBridgingRetain(datos)
        return try {
            conConsulta(kSecValueData to refDatos, kSecAttrAccessControl to acceso) { SecItemAdd(it, null) } == errSecSuccess
        } finally {
            CFRelease(refDatos)
            CFRelease(acceso)
        }
    }

    private fun leerDelLlavero(motivo: String): ResultadoSecreto = memScoped {
        val resultado = alloc<CFTypeRefVar>()
        val refMotivo = CFBridgingRetain(motivo)
        val estado = try {
            conConsulta(kSecReturnData to kCFBooleanTrue, kSecMatchLimit to kSecMatchLimitOne, kSecUseOperationPrompt to refMotivo) {
                SecItemCopyMatching(it, resultado.ptr)
            }
        } finally {
            CFRelease(refMotivo)
        }
        when (estado) {
            errSecSuccess -> {
                val datos = CFBridgingRelease(resultado.value) as? NSData
                val texto = datos?.let { NSString.create(data = it, encoding = NSUTF8StringEncoding)?.toString() }
                if (texto != null) ResultadoSecreto.Ok(texto) else ResultadoSecreto.Fallo(NO_SE_PUDO)
            }
            CANCELADO_LLAVERO -> ResultadoSecreto.Cancelada
            NO_ENCONTRADO -> ResultadoSecreto.Fallo("La huella ya no está activa en este celular. Entra con tu contraseña.")
            else -> ResultadoSecreto.Fallo(NO_SE_PUDO)
        }
    }

    /** Arma la consulta base (clase, servicio, cuenta) + extras, la usa y libera lo que retuvo. */
    private fun <T> conConsulta(vararg extras: Pair<CFStringRef?, CFTypeRef?>, uso: (CFMutableDictionaryRef?) -> T): T {
        val refServicio = CFBridgingRetain(servicio)
        val refCuenta = CFBridgingRetain(CUENTA)
        val dic = CFDictionaryCreateMutable(null, (3 + extras.size).convert(), kCFTypeDictionaryKeyCallBacks.ptr, kCFTypeDictionaryValueCallBacks.ptr)
        try {
            CFDictionaryAddValue(dic, kSecClass, kSecClassGenericPassword)
            CFDictionaryAddValue(dic, kSecAttrService, refServicio)
            CFDictionaryAddValue(dic, kSecAttrAccount, refCuenta)
            extras.forEach { (k, v) -> CFDictionaryAddValue(dic, k, v) }
            return uso(dic)
        } finally {
            CFRelease(dic)
            CFRelease(refServicio)
            CFRelease(refCuenta)
        }
    }

    /** Las caras o huellas registradas cambiaron desde la última vez (la primera vez solo se recuerda). */
    private fun cambioLaBiometria(contexto: LAContext, clave: String): Boolean {
        contexto.canEvaluatePolicy(LAPolicyDeviceOwnerAuthenticationWithBiometrics, null)
        val ahora = contexto.evaluatedPolicyDomainState?.base64EncodedStringWithOptions(0u) ?: return false
        val antes = prefs.stringForKey(clave)
        if (antes == null) { prefs.setObject(ahora, clave); return false }
        return antes != ahora
    }

    private fun recordarEstado(contexto: LAContext, clave: String) {
        contexto.evaluatedPolicyDomainState?.base64EncodedStringWithOptions(0u)?.let { prefs.setObject(it, clave) }
    }

    private fun mensaje(codigo: Long): String = when (codigo) {
        BLOQUEADA -> "Demasiados intentos. Desbloquea el iPhone con tu código y vuelve a intentar."
        SIN_BIOMETRIA_REGISTRADA, SIN_CODIGO -> "Configura Face ID o Touch ID en Ajustes del iPhone."
        else -> "No se reconoció. Vuelve a intentar o entra con tu contraseña."
    }

    private companion object {
        const val CUENTA = "clave-para-entrar"
        const val SOBRE = "llavero-ios:v1" // la contraseña está en el Keychain, no en la base de la app
        const val ESTADO_CANDADO = "huella_estado_candado"
        const val ESTADO_CLAVE = "huella_estado_clave"
        const val NO_SE_PUDO = "No se pudo abrir el acceso con huella: entra con tu contraseña."
        // códigos de LAError (kLAError…) y del Keychain (errSec…)
        const val FALLO = -1L
        const val CANCELADA = -2L // también -4 (sistema) y -9 (app): ver evaluar()
        const val SIN_CODIGO = -5L
        const val SIN_BIOMETRIA_REGISTRADA = -7L
        const val BLOQUEADA = -8L
        const val CANCELADO_LLAVERO = -128
        const val NO_ENCONTRADO = -25300
    }
}
