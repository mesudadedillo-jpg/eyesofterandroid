package com.example.eyesofterapp.seguridad

import com.example.eyesofterapp.db.BaseDeDatos
import com.example.eyesofterapp.db.ejecutar
import com.example.eyesofterapp.db.lista
import com.example.eyesofterapp.db.uno
import com.example.eyesofterapp.model.AccesoHijoDto
import com.example.eyesofterapp.repos.Auditoria
import com.example.eyesofterapp.repos.RolesIdentity
import java.text.Normalizer
import java.util.UUID
import kotlin.random.Random

/**
 * Cómo entra cada hijo del tutor a la app. Mismas reglas que el portal (Servicios/AccesoAlumnos.cs):
 * a un menor NUNCA se le pide correo, teléfono ni otro dato de contacto.
 *  - No entra: su tutor ve todo desde su cuenta.
 *  - Con la cuenta del tutor (alumnos.acceso_con_cuenta_tutor): al iniciar sesión se elige el perfil.
 *  - Con su propia cuenta: usuario y contraseña, sin correo. Si la olvida, el tutor le pone otra.
 * Todo se hace sobre los hijos de ESE tutor: con otro alumno no pasa nada (las funciones devuelven
 * false o un error, y la ruta responde 404).
 */
class AccesoHijos(private val db: BaseDeDatos) {

    suspend fun listar(tutorId: Int): List<AccesoHijoDto> = db.leer { c ->
        c.lista(
            """select a.id, a.nombre, a.apellidos, a.grado, a.grupo, a.nivel, a.acceso_con_cuenta_tutor,
                      (select u.user_name from asp_net_users u where u.alumno_id = a.id limit 1) as usuario
               from alumnos a where a.tutor_id = ? and not a.egresado order by a.nombre""", tutorId
        ) { rs ->
            AccesoHijoDto(
                alumnoId = rs.getInt("id"), nombre = "${rs.getString("nombre")} ${rs.getString("apellidos")}",
                grado = "${rs.getInt("grado")}° ${rs.getString("grupo")} · ${rs.getString("nivel")}",
                conCuentaTutor = rs.getBoolean("acceso_con_cuenta_tutor"), usuarioPropio = rs.getString("usuario"),
                sugerencia = sugerir(rs.getString("nombre"), rs.getString("apellidos")),
            )
        }
    }

    /** Activa o quita "Entra con la cuenta de su tutor". false = no es su hijo. */
    suspend fun cambiarConTutor(tutorId: Int, alumnoId: Int, activar: Boolean, quien: String, ip: String?): Boolean = db.transaccion { c ->
        val n = c.ejecutar("update alumnos set acceso_con_cuenta_tutor = ? where id = ? and tutor_id = ?", activar, alumnoId, tutorId)
        if (n == 1) Auditoria.registrarEn(c, quien, if (activar) "ALUMNO_CON_CUENTA_TUTOR" else "ALUMNO_SIN_CUENTA_TUTOR", "Alumno", alumnoId, "Desde la app", ip)
        n == 1
    }

    sealed interface Resultado {
        data object Hecho : Resultado
        data object NoEsSuHijo : Resultado
        data class Error(val mensaje: String) : Resultado
    }

    /** Crea la cuenta propia del hijo: usuario y contraseña, sin correo. */
    suspend fun crearCuenta(tutorId: Int, alumnoId: Int, usuarioEscrito: String, password: String, quien: String, ip: String?): Resultado {
        val usuario = usuarioEscrito.trim().lowercase()
        if (!FORMATO_USUARIO.matches(usuario))
            return Resultado.Error("El usuario debe tener de 4 a 30 letras sin acentos, números, punto o guion (por ejemplo, ximena.olvera27).")
        RecuperacionPassword.erroresPassword(password).firstOrNull()?.let { return Resultado.Error(it) }
        val hash = PasswordIdentity.hash(password)
        return db.transaccion { c ->
            val nombre = c.uno("select nombre || ' ' || apellidos from alumnos where id = ? and tutor_id = ? for update", alumnoId, tutorId) { it.getString(1) }
                ?: return@transaccion Resultado.NoEsSuHijo
            if (c.uno("select 1 from asp_net_users where alumno_id = ?", alumnoId) { true } == true)
                return@transaccion Resultado.Error("Ya tiene su propia cuenta.")
            val normal = usuario.uppercase()
            if (c.uno("select 1 from asp_net_users where normalized_user_name = ? or normalized_email = ?", normal, normal) { true } == true)
                return@transaccion Resultado.Error("Ese usuario ya está ocupado. Prueba con otro.")
            val id = UUID.randomUUID().toString()
            // Mismas columnas que llena Identity; sin correo (email y normalized_email en null).
            c.ejecutar(
                """insert into asp_net_users (id, nombre_completo, alumno_id, activo, user_name, normalized_user_name, email, normalized_email,
                     email_confirmed, password_hash, security_stamp, concurrency_stamp, phone_number_confirmed, two_factor_enabled,
                     lockout_enabled, access_failed_count, administrador_global, correo_por_verificar)
                   values (?, ?, ?, true, ?, ?, null, null, false, ?, ?, ?, false, false, true, 0, false, false)""",
                id, nombre.take(120), alumnoId, usuario, normal, hash, VerificacionCorreo.nuevoSello(), UUID.randomUUID().toString()
            )
            val roles = c.ejecutar("insert into asp_net_user_roles (user_id, role_id) select ?, id from asp_net_roles where normalized_name = ?",
                id, RolesIdentity.ALUMNO.uppercase())
            check(roles == 1) { "No existe el rol Alumno en asp_net_roles" }
            Auditoria.registrarEn(c, quien, "CREAR_CUENTA_ALUMNO", "Usuario", id, "$usuario ($nombre) desde la app", ip)
            Resultado.Hecho
        }
    }

    /** Contraseña nueva para la cuenta propia del hijo (no tiene correo para recuperarla). Cierra sus sesiones. */
    suspend fun cambiarPassword(tutorId: Int, alumnoId: Int, password: String, quien: String, ip: String?): Resultado {
        RecuperacionPassword.erroresPassword(password).firstOrNull()?.let { return Resultado.Error(it) }
        val hash = PasswordIdentity.hash(password)
        return db.transaccion { c ->
            if (c.uno("select 1 from alumnos where id = ? and tutor_id = ?", alumnoId, tutorId) { true } != true) return@transaccion Resultado.NoEsSuHijo
            val id = c.uno(
                "update asp_net_users set password_hash = ?, security_stamp = ?, access_failed_count = 0, lockout_end = null where alumno_id = ? returning id",
                hash, VerificacionCorreo.nuevoSello(), alumnoId
            ) { it.getString(1) } ?: return@transaccion Resultado.Error("No tiene cuenta propia.")
            Auditoria.registrarEn(c, quien, "CAMBIAR_PASSWORD_ALUMNO", "Usuario", id, "Desde la app", ip)
            Resultado.Hecho
        }
    }

    /** Quita la cuenta propia del hijo. Sus resultados se conservan (son del alumno, no de la cuenta). */
    suspend fun quitarCuenta(tutorId: Int, alumnoId: Int, quien: String, ip: String?): Resultado = db.transaccion { c ->
        if (c.uno("select 1 from alumnos where id = ? and tutor_id = ?", alumnoId, tutorId) { true } != true) return@transaccion Resultado.NoEsSuHijo
        val id = c.uno("select id from asp_net_users where alumno_id = ?", alumnoId) { it.getString(1) } ?: return@transaccion Resultado.Hecho
        c.ejecutar("delete from notificaciones where usuario_id = ?", id)
        c.ejecutar("delete from dispositivos where usuario_id = ?", id)
        c.ejecutar("delete from asp_net_users where id = ?", id)
        Auditoria.registrarEn(c, quien, "QUITAR_CUENTA_ALUMNO", "Usuario", id, "Desde la app", ip)
        Resultado.Hecho
    }

    companion object {
        /** Igual que AccesoAlumnos.FormatoUsuario del portal. */
        val FORMATO_USUARIO = Regex("^[a-z0-9][a-z0-9._-]{3,29}$")

        fun slug(texto: String): String =
            Normalizer.normalize(texto, Normalizer.Form.NFD).filter { it.isLetterOrDigit() && it.code < 128 }.lowercase()

        /** nombre.apellido y dos números (el tutor puede cambiarlo). */
        fun sugerir(nombre: String, apellidos: String): String =
            "${slug(nombre.substringBefore(' '))}.${slug(apellidos.substringBefore(' '))}".take(24) + Random.nextInt(10, 100)
    }
}
