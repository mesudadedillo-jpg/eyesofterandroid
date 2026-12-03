package com.example.eyesofterapp.seguridad

import com.example.eyesofterapp.db.BaseDeDatos
import com.example.eyesofterapp.db.ejecutar
import com.example.eyesofterapp.db.entero
import com.example.eyesofterapp.db.lista
import com.example.eyesofterapp.db.uno
import com.example.eyesofterapp.notificaciones.EnvioCodigos
import com.example.eyesofterapp.repos.Auditoria
import com.example.eyesofterapp.repos.Usuario
import com.example.eyesofterapp.repos.UsuarioRepository
import org.slf4j.LoggerFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.util.UUID

/** Resultado de escribir el código. [clave] viaja a la app en "codigo" (CODIGO_INCORRECTO, CODIGO_VENCIDO). */
data class ResultadoVerificacion(val exito: Boolean, val clave: String? = null, val mensaje: String? = null)

/**
 * Confirmar el correo de una cuenta de tutor creada en la app, con un código de 6 dígitos.
 *
 * Son las MISMAS reglas del portal (eyesofterweb/EyesofterWeb/Servicios/VerificacionCorreo.cs)
 * sobre la misma tabla codigos_verificacion: un código pedido en la app sirve en el portal y al
 * revés. Si cambias una regla aquí, cámbiala allá (y en docs/REGISTRO_TUTORES.md del portal).
 *
 *  - Vence en 15 minutos, 5 intentos; pedir otro anula el anterior.
 *  - Máximo un código por minuto y 5 por hora por cuenta.
 *  - Solo se guarda la huella HMAC con la llave de datos, nunca el código.
 *  - El propósito de la huella es "verificacion", distinto de "recuperacion": un código para
 *    confirmar el correo no sirve para cambiar la contraseña, ni al revés.
 */
class VerificacionCorreo(
    private val db: BaseDeDatos,
    private val usuarios: UsuarioRepository,
    private val cifrado: CifradoDatos,
    private val auditoria: Auditoria,
    private val envio: EnvioCodigos,
    private val reloj: () -> Instant = Instant::now,
) {
    private val log = LoggerFactory.getLogger(VerificacionCorreo::class.java)
    private val azar = SecureRandom()

    /** Cuenta activa con ese correo que todavía debe confirmarlo; si no, null. */
    suspend fun buscarPendiente(correo: String): Usuario? {
        val texto = correo.trim()
        if (texto.isEmpty() || '@' !in texto) return null
        return usuarios.credenciales(texto)?.usuario
            ?.takeIf { it.activo && it.correoPorVerificar && it.email.equals(texto, ignoreCase = true) }
    }

    /** Segundos que faltan para poder pedir otro código (0 = ya puede). */
    suspend fun segundosParaReenviar(usuarioId: String): Int {
        val ahora = reloj()
        val ultimo = db.leer { c ->
            c.uno("select max(creado_en) from codigos_verificacion where usuario_id = ?", usuarioId) { it.getTimestamp(1)?.toInstant() }
        } ?: return 0
        val faltan = SEGUNDOS_ENTRE_CODIGOS - (ahora.epochSecond - ultimo.epochSecond)
        return faltan.coerceIn(0, SEGUNDOS_ENTRE_CODIGOS).toInt()
    }

    /**
     * Crea un código nuevo y lo manda al correo. Devuelve false si la cuenta no lo necesita o si
     * rebasó el límite (1 por minuto, 5 por hora). Quien llama NO le dice a la persona cuál fue el
     * caso: la respuesta hacia fuera es siempre la misma.
     */
    suspend fun enviar(u: Usuario, ip: String?): Boolean {
        if (!u.activo || !u.correoPorVerificar || u.email.isBlank()) return false
        val ahora = reloj()
        val codigo = "%06d".format(azar.nextInt(1_000_000))

        val creado = db.transaccion { c ->
            val recientes = c.lista("select creado_en from codigos_verificacion where usuario_id = ? and creado_en > ?", u.id, ahora.minusSeconds(3600)) {
                it.getTimestamp(1).toInstant()
            }
            if (recientes.size >= CODIGOS_POR_HORA || recientes.any { it.isAfter(ahora.minusSeconds(SEGUNDOS_ENTRE_CODIGOS)) }) return@transaccion false
            // Pedir otro código anula los anteriores.
            c.ejecutar("update codigos_verificacion set usado_en = ? where usuario_id = ? and usado_en is null", ahora, u.id)
            c.ejecutar(
                "insert into codigos_verificacion (usuario_id, codigo_hash, creado_en, vence_en, intentos, ip) values (?, ?, ?, ?, 0, ?)",
                u.id, huella(u.id, codigo), ahora, ahora.plusSeconds(MINUTOS_VIGENCIA * 60), ip?.take(45)
            )
            true
        }
        if (!creado) {
            log.info("Verificación de correo: límite de códigos para la cuenta ${u.id}")
            return false
        }
        if (!envio.verificacion(u.email, u.nombre, codigo)) log.warn("No se pudo enviar el código de verificación a la cuenta ${u.id}")
        return true
    }

    /** Si el código es el vigente de esa cuenta, la cuenta queda confirmada y ya puede entrar. */
    suspend fun verificar(correo: String, codigo: String, ip: String?): ResultadoVerificacion {
        val u = buscarPendiente(correo) ?: return VENCIDO
        val ahora = reloj()
        val limpio = codigo.filter(Char::isDigit)
        val resultado = db.transaccion { c ->
            // "for update": dos peticiones al mismo tiempo no se reparten los intentos.
            val (id, hash, intentos) = c.uno(
                "select id, codigo_hash, intentos from codigos_verificacion where usuario_id = ? and usado_en is null and vence_en > ? order by creado_en desc limit 1 for update",
                u.id, ahora
            ) { Triple(it.getInt("id"), it.getString("codigo_hash"), it.entero("intentos") ?: 0) } ?: return@transaccion VENCIDO
            if (intentos >= INTENTOS_MAX) return@transaccion ResultadoVerificacion(false, CLAVE_CODIGO_VENCIDO, "Ese código ya no sirve por demasiados intentos. Pide uno nuevo.")
            // El intento se cuenta ANTES de comparar.
            c.ejecutar("update codigos_verificacion set intentos = intentos + 1 where id = ?", id)
            // Comparación en tiempo constante: no se puede adivinar el código midiendo cuánto tarda.
            if (!MessageDigest.isEqual(huella(u.id, limpio).toByteArray(), hash.toByteArray())) {
                val quedan = INTENTOS_MAX - (intentos + 1)
                return@transaccion ResultadoVerificacion(false, CLAVE_CODIGO_INCORRECTO, when {
                    quedan > 1 -> "El código no es correcto. Te quedan $quedan intentos."
                    quedan == 1 -> "El código no es correcto. Te queda 1 intento."
                    else -> "El código no es correcto y ya no sirve. Pide uno nuevo."
                })
            }
            // "where usado_en is null": el mismo código no se usa dos veces.
            if (c.ejecutar("update codigos_verificacion set usado_en = ? where id = ? and usado_en is null", ahora, id) == 0) return@transaccion VENCIDO
            // Nuevo sello de seguridad, como hace Identity al cambiar datos de la cuenta.
            c.ejecutar(
                "update asp_net_users set correo_por_verificar = false, email_confirmed = true, security_stamp = ?, concurrency_stamp = ? where id = ?",
                nuevoSello(azar), UUID.randomUUID().toString(), u.id
            )
            Auditoria.registrarEn(c, u.email, "CORREO_VERIFICADO", "Usuario", u.id, "Desde la app", ip)
            ResultadoVerificacion(true)
        }
        if (resultado.clave == CLAVE_CODIGO_INCORRECTO) auditoria.registrar(u.email, "VERIFICAR_CORREO_FALLIDO", "Usuario", u.id, ip = ip, exito = false)
        return resultado
    }

    private fun huella(usuarioId: String, codigo: String) = cifrado.firma(PROPOSITO, "$usuarioId:$codigo")

    companion object {
        const val MINUTOS_VIGENCIA = 15L
        const val INTENTOS_MAX = 5
        const val SEGUNDOS_ENTRE_CODIGOS = 60L
        const val CODIGOS_POR_HORA = 5
        private const val PROPOSITO = "verificacion"

        const val CLAVE_CODIGO_INCORRECTO = "CODIGO_INCORRECTO"
        const val CLAVE_CODIGO_VENCIDO = "CODIGO_VENCIDO"

        private val VENCIDO = ResultadoVerificacion(false, CLAVE_CODIGO_VENCIDO, "El código no es válido o ya venció. Pide uno nuevo.")

        /** Como el SecurityStamp de Identity: 32 caracteres Base32. */
        fun nuevoSello(azar: SecureRandom = SecureRandom()): String {
            val alfabeto = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
            return (1..32).map { alfabeto[azar.nextInt(32)] }.joinToString("")
        }
    }
}
