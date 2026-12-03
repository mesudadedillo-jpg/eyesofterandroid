package com.example.eyesofterapp.seguridad

import com.auth0.jwk.JwkProvider
import com.auth0.jwk.JwkProviderBuilder
import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import com.example.eyesofterapp.notificaciones.EnvioCodigos
import com.example.eyesofterapp.repos.Auditoria
import com.example.eyesofterapp.repos.UsuarioRepository
import com.example.eyesofterapp.routes.Autenticacion
import com.example.eyesofterapp.routes.revisarCuenta
import com.example.eyesofterapp.Servicios
import io.ktor.http.HttpStatusCode
import org.slf4j.LoggerFactory
import java.net.URI
import java.security.interfaces.RSAPublicKey
import java.time.Duration
import java.util.concurrent.TimeUnit

/** Lo que el servidor confía del "ID token" de Google, ya con la firma revisada. */
data class IdentidadGoogle(
    /** Identificador fijo de la cuenta de Google ("sub"). No cambia aunque cambie el correo. */
    val sub: String,
    /** Correo de la cuenta de Google en minúsculas, o null si no vino. */
    val correo: String?,
    /** Google confirma que el correo es de esa persona (email_verified). */
    val correoVerificado: Boolean,
)

/** Revisa un ID token de Google. Devuelve null si no es válido. Las pruebas pasan uno falso. */
fun interface VerificadorGoogle {
    fun verificar(idToken: String): IdentidadGoogle?
}

/**
 * Verificador real: comprueba la firma con las llaves públicas de Google
 * (https://www.googleapis.com/oauth2/v3/certs, guardadas en caché), el emisor, que no haya
 * vencido y que el token sea para ALGUNA de nuestras apps ([clientIds]: web/Android y escritorio).
 * Sin esta última revisión, un token que otra app cualquiera obtuvo de Google serviría aquí.
 */
class VerificadorGoogleReal(private val clientIds: List<String>) : VerificadorGoogle {
    private val log = LoggerFactory.getLogger(VerificadorGoogleReal::class.java)
    private val llaves: JwkProvider = JwkProviderBuilder(URI("https://www.googleapis.com/oauth2/v3/certs").toURL())
        .cached(10, 24, TimeUnit.HOURS)
        .rateLimited(10, 1, TimeUnit.MINUTES)
        .build()

    override fun verificar(idToken: String): IdentidadGoogle? = try {
        val sinVerificar = JWT.decode(idToken)
        val llave = llaves.get(sinVerificar.keyId).publicKey as RSAPublicKey
        val token = JWT.require(Algorithm.RSA256(llave, null))
            .withIssuer("https://accounts.google.com", "accounts.google.com")
            .withAnyOfAudience(*clientIds.toTypedArray())
            .acceptLeeway(60) // hasta 1 min de diferencia entre relojes
            .build()
            .verify(idToken)
        IdentidadGoogle(
            sub = token.subject,
            correo = token.getClaim("email").asString()?.trim()?.lowercase()?.takeIf { it.contains('@') },
            correoVerificado = token.getClaim("email_verified").asBoolean() == true,
        )
    } catch (e: Exception) {
        log.info("ID token de Google rechazado: {}", e.message)
        null
    }
}

/** Por qué no se pudo entrar con Google. Mismos motivos y textos que el portal (RechazoGoogle). */
enum class RechazoGoogle(val mensaje: String) {
    SIN_CORREO("Google no compartió el correo de tu cuenta. Vuelve a intentarlo y acepta compartir tu correo."),
    CORREO_NO_VERIFICADO("Google no ha verificado el correo de esa cuenta. Verifícalo en Google o entra con tu correo y contraseña."),
    SIN_CUENTA("Ese correo de Google no tiene cuenta en EYESOFTER. Pide a la Dirección o a Enfermería de la escuela que te den de alta con ese correo, o entra con el correo que te registraron."),
    CUENTA_DESACTIVADA("Tu cuenta está desactivada. Comunícate con la Dirección de la escuela."),
    OTRA_CUENTA_GOOGLE("Tu cuenta de EYESOFTER ya está vinculada con otra cuenta de Google. Entra con esa, o con tu correo y contraseña."),
    GOOGLE_DE_OTRA_CUENTA("Esa cuenta de Google ya está vinculada con otra cuenta de EYESOFTER. Elige otra cuenta de Google."),
}

/**
 * "Iniciar sesión con Google" para la app y el escritorio. Copia las reglas del portal
 * (EyesofterWeb/Servicios/AccesoGoogle.cs) y usa la MISMA tabla asp_net_user_logins con el
 * proveedor "Google", así que una cuenta vinculada en la web también entra en la app y al revés:
 *  1. Si la cuenta de Google ya está vinculada, se reconoce por su "sub" (no por el correo).
 *  2. La primera vez se vincula con la cuenta de EYESOFTER del MISMO correo, solo si Google
 *     lo verificó. No se crean cuentas nuevas con Google.
 *  3. Una cuenta de EYESOFTER tiene UNA sola cuenta de Google.
 *  4. Al vincular se manda un correo de aviso (por si no fue la persona).
 *  5. Después se aplican las mismas revisiones que con contraseña: bloqueo, cuenta activa,
 *     rol, correo confirmado y verificación en dos pasos.
 */
class AccesoGoogle(
    private val servicios: Servicios,
    private val usuarios: UsuarioRepository,
    private val auditoria: Auditoria,
    private val envio: EnvioCodigos,
    /** null = Google no está configurado en el servidor. */
    private val verificador: VerificadorGoogle?,
) {
    suspend fun autenticar(idToken: String, ip: String, codigo: String?): Autenticacion {
        val verif = verificador
            ?: return Autenticacion.Fallida(HttpStatusCode.ServiceUnavailable, "El inicio de sesión con Google no está disponible por ahora.", "GOOGLE_NO_CONFIGURADO")
        val g = idToken.takeIf { it.isNotBlank() && it.length < 8192 }?.let { verif.verificar(it) }
            ?: return Autenticacion.Fallida(HttpStatusCode.Unauthorized, "Google no confirmó tu cuenta. Vuelve a intentarlo.", "GOOGLE_TOKEN_INVALIDO")

        // 1. Ya vinculada.
        val vinculada = usuarios.idPorLoginExterno(PROVEEDOR, g.sub)
        val usuarioId = vinculada ?: run {
            // 2. Primera vez: por el correo verificado.
            val correo = g.correo ?: return rechazar(RechazoGoogle.SIN_CORREO, null, ip)
            if (!g.correoVerificado) return rechazar(RechazoGoogle.CORREO_NO_VERIFICADO, correo, ip)
            val cuenta = usuarios.credenciales(correo)?.usuario ?: return rechazar(RechazoGoogle.SIN_CUENTA, correo, ip)
            if (!cuenta.activo) return rechazar(RechazoGoogle.CUENTA_DESACTIVADA, correo, ip)
            // 3. Una sola cuenta de Google por cuenta de EYESOFTER.
            if (usuarios.tieneLoginExterno(cuenta.id, PROVEEDOR)) return rechazar(RechazoGoogle.OTRA_CUENTA_GOOGLE, correo, ip)
            if (!usuarios.agregarLoginExterno(cuenta.id, PROVEEDOR, g.sub, PROVEEDOR)) {
                // Otra petición la vinculó al mismo tiempo.
                val otra = usuarios.idPorLoginExterno(PROVEEDOR, g.sub)
                if (otra != cuenta.id) return rechazar(RechazoGoogle.GOOGLE_DE_OTRA_CUENTA, correo, ip)
            } else {
                auditoria.registrar(cuenta.email, "GOOGLE_VINCULADA", "Usuario", cuenta.id, "Cuenta de Google $correo", ip = ip)
                // 4. Aviso por correo (si falla el envío, el inicio de sesión sigue).
                runCatching { envio.aviso(cuenta.email, "EYESOFTER: vinculaste tu cuenta de Google", textoAviso(cuenta.nombre, correo)) }
            }
            cuenta.id
        }

        // 5. Mismas revisiones que con contraseña.
        val cred = usuarios.credencialesPorId(usuarioId)
            ?: return Autenticacion.Fallida(HttpStatusCode.Unauthorized, "No se pudo iniciar sesión con Google.", "GOOGLE_TOKEN_INVALIDO")
        val ahora = servicios.reloj()
        val bloqueo = cred.bloqueadaHasta?.takeIf { cred.bloqueoHabilitado && it.isAfter(ahora) }
        if (bloqueo != null) {
            val minutos = Duration.between(ahora, bloqueo).toMinutes() + 1
            return Autenticacion.Fallida(HttpStatusCode.TooManyRequests, "Cuenta bloqueada por intentos fallidos. Intenta de nuevo en $minutos min.")
        }
        if (!cred.usuario.activo) return rechazar(RechazoGoogle.CUENTA_DESACTIVADA, cred.usuario.email, ip)
        return revisarCuenta(servicios, cred.usuario, ip, codigo)
    }

    private suspend fun rechazar(motivo: RechazoGoogle, correo: String?, ip: String): Autenticacion {
        auditoria.registrar(correo?.take(256), "LOGIN_GOOGLE_RECHAZADO", detalle = motivo.name, ip = ip, exito = false)
        // Siempre 403: Google sí dijo quién es; lo que falta es una cuenta de EYESOFTER válida.
        return Autenticacion.Fallida(HttpStatusCode.Forbidden, motivo.mensaje, "GOOGLE_" + motivo.name)
    }

    private fun textoAviso(nombre: String, correoGoogle: String): String {
        val portal = servicios.config.urlPortal.trimEnd('/')
        return "Hola, $nombre:\n\nSe vinculó la cuenta de Google $correoGoogle con tu cuenta de EYESOFTER. " +
            "Desde ahora puedes entrar con el botón \"Iniciar sesión con Google\" en el portal, la app y el sistema de escritorio.\n\n" +
            "Tu contraseña sigue funcionando.\n\n¿No fuiste tú? Cambia tu contraseña, quita Google en $portal/Cuenta/Google y avisa a la Dirección de la escuela."
    }

    companion object {
        /** Mismo nombre de proveedor que guarda el portal en asp_net_user_logins. */
        const val PROVEEDOR = "Google"
    }
}
