package com.example.eyesofterapp.seguridad

import com.example.eyesofterapp.db.BaseDeDatos
import com.example.eyesofterapp.db.ejecutar
import com.example.eyesofterapp.db.lista
import com.example.eyesofterapp.db.uno
import com.example.eyesofterapp.model.PlantelDto
import com.example.eyesofterapp.model.RegistroTutorDto
import com.example.eyesofterapp.notificaciones.EnvioCodigos
import com.example.eyesofterapp.repos.Auditoria
import com.example.eyesofterapp.repos.RolesIdentity
import com.example.eyesofterapp.repos.UsuarioRepository
import org.slf4j.LoggerFactory
import java.sql.SQLException
import java.time.Instant
import java.util.UUID

/**
 * Registro de tutores desde la app (contrato: eyesofterweb/docs/REGISTRO_TUTORES.md).
 *
 * Reglas importantes:
 *  - La cuenta SIEMPRE queda con el rol Tutor. No hay forma de pedir otro rol: ni el DTO tiene
 *    ese campo ni este código lo lee. El personal escolar sigue recibiendo su cuenta de Dirección.
 *  - La cuenta nace con correo_por_verificar = true: no puede entrar hasta escribir el código.
 *  - Si el correo ya tiene cuenta, NO se crea nada y la respuesta es la misma que en el caso
 *    normal: así nadie puede averiguar qué correos están registrados.
 *  - La cuenta no tiene alumnos: el tutor los SOLICITA y Dirección los aprueba (C-RC-06).
 */
class RegistroTutores(
    private val db: BaseDeDatos,
    private val usuarios: UsuarioRepository,
    private val verificacion: VerificacionCorreo,
    private val envio: EnvioCodigos,
    private val versionAviso: String,
    private val reloj: () -> Instant = Instant::now,
) {
    private val log = LoggerFactory.getLogger(RegistroTutores::class.java)

    /** Escuelas activas, por nombre. Es lo único que se muestra sin sesión. */
    suspend fun planteles(): List<PlantelDto> = db.leer { c ->
        c.lista("select id, nombre from planteles where activo order by nombre") { PlantelDto(it.getInt("id"), it.getString("nombre")) }
    }

    /**
     * Crea la cuenta (o, si el correo ya existe, avisa al dueño por correo).
     * Devuelve el primer problema de los datos, o null si se aceptaron.
     */
    suspend fun registrar(e: RegistroTutorDto, ip: String?): String? {
        val d = limpiar(e)
        validar(d)?.let { return it }
        if (!plantelActivo(d.plantelId)) return "Elige una escuela de la lista."

        // El hash se calcula SIEMPRE, exista o no la cuenta: así las dos respuestas tardan lo mismo.
        val hash = PasswordIdentity.hash(d.password)

        val existente = usuarios.credenciales(d.correo)?.usuario
        if (existente != null) {
            // SUPOSICIÓN: si la cuenta que ya existe es una del registro que nunca se confirmó,
            // se le manda otro código (en vez del aviso de "ya tienes cuenta"): así quien perdió
            // el código puede terminar su registro. La contraseña que escribió ahora NO cambia la
            // de la cuenta: para eso está "¿Olvidaste tu contraseña?".
            if (existente.correoPorVerificar) verificacion.enviar(existente, ip)
            else avisarCuentaExistente(existente.id, existente.email, existente.nombre, ip)
            return null
        }

        val usuarioId = UUID.randomUUID().toString()
        val ahora = reloj()
        try {
            db.transaccion { c ->
                val tutorId = c.uno(
                    "insert into tutores (nombre, apellidos, telefono, correo, parentesco, plantel_id) values (?, ?, ?, ?, ?, ?) returning id",
                    d.nombre, d.apellidos, d.telefono, d.correo, d.parentesco, d.plantelId
                ) { it.getInt(1) }!!
                val normalizado = d.correo.uppercase()
                // Mismas columnas que llena Identity al crear una cuenta en el portal.
                c.ejecutar(
                    """insert into asp_net_users (id, nombre_completo, tutor_id, activo, user_name, normalized_user_name, email, normalized_email,
                         email_confirmed, password_hash, security_stamp, concurrency_stamp, phone_number_confirmed, two_factor_enabled,
                         lockout_enabled, access_failed_count, administrador_global, correo_por_verificar)
                       values (?, ?, ?, true, ?, ?, ?, ?, false, ?, ?, ?, false, false, true, 0, false, true)""",
                    usuarioId, "${d.nombre} ${d.apellidos}".take(120), tutorId, d.correo, normalizado, d.correo, normalizado,
                    hash, VerificacionCorreo.nuevoSello(), UUID.randomUUID().toString()
                )
                // El rol se busca por nombre y es SIEMPRE Tutor.
                val roles = c.ejecutar(
                    "insert into asp_net_user_roles (user_id, role_id) select ?, id from asp_net_roles where normalized_name = ?",
                    usuarioId, RolesIdentity.TUTOR.uppercase()
                )
                check(roles == 1) { "No existe el rol Tutor en asp_net_roles" }
                // Aceptó el aviso de privacidad al registrarse (C-RC-08): queda la constancia.
                c.ejecutar(
                    "insert into consentimientos (usuario_id, version_aviso, aceptado_en, medio, ip) values (?, ?, ?, 'app', ?)",
                    usuarioId, versionAviso, ahora, ip?.take(45)
                )
                Auditoria.registrarEn(c, d.correo, "REGISTRO_TUTOR", "Usuario", usuarioId, "Cuenta de tutor creada desde la app", ip, plantelId = d.plantelId)
            }
        } catch (ex: SQLException) {
            // 23505 = llave única repetida. Si es porque alguien registró el MISMO correo al mismo
            // tiempo (ya existe la cuenta), se responde igual que si todo hubiera salido bien.
            // Cualquier otro error se deja pasar para que se vea en los registros.
            if (ex.sqlState == "23505" && usuarios.credenciales(d.correo) != null) return null
            throw ex
        }
        usuarios.porId(usuarioId)?.let { verificacion.enviar(it, ip) }
        return null
    }

    /** Correo al dueño de una cuenta que ya existe. Máximo uno por hora por cuenta. */
    private suspend fun avisarCuentaExistente(usuarioId: String, email: String, nombre: String, ip: String?) {
        if (email.isBlank()) return
        // La bitácora guarda la hora real (Instant.now()), así que se compara con la hora real.
        val recientes = db.leer { c ->
            c.uno(
                "select count(*) from auditoria where accion = 'REGISTRO_CORREO_EXISTENTE' and entidad_id = ? and fecha > ?",
                usuarioId, Instant.now().minusSeconds(3600)
            ) { it.getInt(1) } ?: 0
        }
        if (recientes > 0) return
        db.transaccion { c -> Auditoria.registrarEn(c, email, "REGISTRO_CORREO_EXISTENTE", "Usuario", usuarioId, "Intento de registro con un correo que ya tiene cuenta", ip) }
        val enviado = envio.aviso(
            email, "EYESOFTER: ya tienes una cuenta",
            "Hola, $nombre:\n\nAlguien intentó crear una cuenta de tutor en EYESOFTER con este correo, pero ya tienes una.\n\n" +
                "Si fuiste tú, inicia sesión con tu contraseña. Si la olvidaste, usa \"¿Olvidaste tu contraseña?\" en la app o en el portal.\n\n" +
                "Si no fuiste tú, ignora este correo: tu cuenta no cambió."
        )
        if (!enviado) log.warn("No se pudo enviar el aviso de cuenta existente a la cuenta $usuarioId")
    }

    private suspend fun plantelActivo(id: Int) = db.leer { c -> c.uno("select activo from planteles where id = ?", id) { it.getBoolean(1) } ?: false }

    companion object {
        val PARENTESCOS = listOf("Madre", "Padre", "Tutor legal", "Abuela", "Abuelo", "Otro")
        private val CORREO = Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")

        /** Quita espacios de más; el teléfono se queda solo con dígitos. */
        fun limpiar(e: RegistroTutorDto) = e.copy(
            nombre = e.nombre.trim().replace(Regex("\\s+"), " "),
            apellidos = e.apellidos.trim().replace(Regex("\\s+"), " "),
            telefono = e.telefono.filter(Char::isDigit),
            parentesco = e.parentesco.trim(),
            correo = e.correo.trim(),
        )

        /**
         * Mismas reglas que la app (RegistroViewModel.validar) y el portal (Models/Tutor.cs).
         * Devuelve el primer problema o null si todo está bien.
         */
        fun validar(d: RegistroTutorDto): String? = when {
            d.nombre.length !in 2..80 -> "El nombre debe tener entre 2 y 80 caracteres."
            d.apellidos.length !in 2..100 -> "Los apellidos deben tener entre 2 y 100 caracteres."
            d.telefono.length != 10 -> "El celular debe tener 10 dígitos."
            d.parentesco !in PARENTESCOS -> "Elige tu parentesco de la lista."
            d.correo.length > 120 || !CORREO.matches(d.correo) -> "Escribe un correo válido."
            d.plantelId <= 0 -> "Elige la escuela de tu hijo o hija."
            !d.aceptaAviso -> "Para crear tu cuenta debes aceptar el aviso de privacidad."
            else -> RecuperacionPassword.erroresPassword(d.password).firstOrNull()
        }
    }
}
