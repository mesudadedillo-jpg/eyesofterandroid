package com.example.eyesofterapp.repos

import com.example.eyesofterapp.db.BaseDeDatos
import com.example.eyesofterapp.db.instante
import com.example.eyesofterapp.db.lista
import com.example.eyesofterapp.db.uno
import com.example.eyesofterapp.model.SolicitudAlumnoDto
import com.example.eyesofterapp.model.SolicitudAlumnoEntradaDto
import java.sql.Connection
import java.sql.ResultSet
import java.time.Instant
import java.time.LocalDate
import java.time.Period
import java.time.format.DateTimeParseException

/**
 * Solicitudes de alta de alumno que hace el tutor desde la app (tabla solicitudes_alumno del portal).
 *
 * La solicitud NO crea el alumno: queda "Pendiente" hasta que Dirección la revisa en el portal
 * (Más → Solicitudes de alumnos), le pone matrícula y la aprueba (C-RC-06). Este servidor solo
 * las crea y las lista; aprobar y rechazar se hace en el portal.
 */
class SolicitudAlumnoRepository(private val db: BaseDeDatos) {

    private val select = """
        select s.id, s.nombre, s.apellidos, p.nombre as plantel, s.nivel, s.grado, s.grupo, s.estado, s.motivo_rechazo, s.creada_en
        from solicitudes_alumno s join planteles p on p.id = s.plantel_id
    """.trimIndent()

    private fun dto(rs: ResultSet) = SolicitudAlumnoDto(
        id = rs.getInt("id"), nombre = rs.getString("nombre"), apellidos = rs.getString("apellidos"), plantel = rs.getString("plantel"),
        nivel = rs.getString("nivel"), grado = rs.getInt("grado"), grupo = rs.getString("grupo"), estado = rs.getString("estado"),
        motivoRechazo = rs.getString("motivo_rechazo"), creadaEn = rs.instante("creada_en")!!.toString(),
    )

    /** Las solicitudes de ESE tutor, la más nueva primero. */
    suspend fun delTutor(tutorId: Int): List<SolicitudAlumnoDto> = db.leer { c ->
        c.lista("$select where s.tutor_id = ? order by s.creada_en desc, s.id desc", tutorId, fila = ::dto)
    }

    suspend fun plantelActivo(id: Int): Boolean = db.leer { c -> c.uno("select activo from planteles where id = ?", id) { it.getBoolean(1) } ?: false }

    /**
     * Crea la solicitud "Pendiente" y, en la MISMA transacción, deja el aviso para Dirección de esa
     * escuela. null = el tutor ya tiene [MAX_PENDIENTES] solicitudes pendientes.
     */
    suspend fun crear(tutorId: Int, tutorNombre: String, usuario: String, e: SolicitudAlumnoEntradaDto, nacimiento: LocalDate,
                      ip: String?, ahora: Instant): SolicitudAlumnoDto? = db.transaccion { c ->
        // Se bloquea la fila del tutor: dos envíos al mismo tiempo no se saltan el máximo.
        c.uno("select id from tutores where id = ? for update", tutorId) { it.getInt(1) }
        val pendientes = c.uno("select count(*) from solicitudes_alumno where tutor_id = ? and estado = 'Pendiente'", tutorId) { it.getInt(1) } ?: 0
        if (pendientes >= MAX_PENDIENTES) return@transaccion null

        val id = c.uno(
            """insert into solicitudes_alumno (tutor_id, plantel_id, nombre, apellidos, fecha_nacimiento, nivel, grado, grupo, usa_lentes, estado, creada_en, curp)
               values (?, ?, ?, ?, ?, ?, ?, ?, ?, 'Pendiente', ?, ?) returning id""",
            tutorId, e.plantelId, e.nombre, e.apellidos, nacimiento, e.nivel, e.grado, e.grupo, e.usaLentes, ahora, e.curp.ifEmpty { null }
        ) { it.getInt(1) }!!

        avisarDireccion(c, e.plantelId, id, tutorNombre, e, ahora)
        Auditoria.registrarEn(c, usuario, "SOLICITUD_ALUMNO_CREADA", "SolicitudAlumno", id, "${e.nombre} ${e.apellidos}", ip, plantelId = e.plantelId)
        c.uno("$select where s.id = ?", id, fila = ::dto)
    }

    /** Mismo criterio que Notificador.APersonalDeLaEscuelaAsync del portal: Dirección asignada a ESA escuela. */
    private fun avisarDireccion(c: Connection, plantelId: Int, solicitudId: Int, tutorNombre: String, e: SolicitudAlumnoEntradaDto, ahora: Instant) {
        UsuarioRepository.idsConRolEnPlantel(c, RolesIdentity.DIRECCION, plantelId).forEach {
            NotificacionRepository.crearEn(
                c, it, TIPO_NOTIFICACION, "Nueva solicitud de alta de alumno",
                "$tutorNombre pidió dar de alta a ${e.nombre} ${e.apellidos} (${e.grado}° ${e.grupo}, ${e.nivel}). " +
                    "Revísala en el portal: Más → Solicitudes de alumnos.",
                mapOf("ruta" to "solicitudes-alumno", "solicitudId" to "$solicitudId"), ahora
            )
        }
    }

    companion object {
        const val MAX_PENDIENTES = 10
        const val TIPO_NOTIFICACION = "SOLICITUD_ALUMNO"
        val NIVELES = listOf("Primaria", "Secundaria")
        val GRUPOS = listOf("A", "B", "C", "D", "E", "F")

        /** Quita espacios de más y pone el grupo en mayúscula. */
        fun limpiar(e: SolicitudAlumnoEntradaDto) = e.copy(
            nombre = e.nombre.trim().replace(Regex("\\s+"), " "),
            apellidos = e.apellidos.trim().replace(Regex("\\s+"), " "),
            fechaNacimiento = e.fechaNacimiento.trim(),
            nivel = e.nivel.trim(),
            grupo = e.grupo.trim().uppercase(),
            curp = Curp.normalizar(e.curp),
        )

        /** "AAAA-MM-DD" a fecha; null si no es una fecha real (por ejemplo 2017-02-30). */
        fun fecha(texto: String): LocalDate? = try { LocalDate.parse(texto) } catch (_: DateTimeParseException) { null }

        /**
         * Mismas reglas que Models/Alumno.cs del portal y MisAlumnosViewModel.validar de la app.
         * [hoy] es la fecha en México. Devuelve el primer problema o null.
         */
        fun validar(e: SolicitudAlumnoEntradaDto, hoy: LocalDate): String? {
            val nacimiento = fecha(e.fechaNacimiento)
            return when {
                e.nombre.length !in 2..80 -> "El nombre debe tener entre 2 y 80 caracteres."
                e.apellidos.length !in 2..100 -> "Los apellidos deben tener entre 2 y 100 caracteres."
                nacimiento == null -> "Escribe una fecha de nacimiento válida."
                nacimiento.isAfter(hoy) -> "La fecha de nacimiento no puede ser futura."
                Period.between(nacimiento, hoy).years !in 5..17 -> "La edad del alumno debe estar entre 5 y 17 años."
                e.nivel !in NIVELES -> "Elige Primaria o Secundaria."
                e.grado !in 1..6 -> "El grado debe estar entre 1 y 6."
                e.nivel == "Secundaria" && e.grado > 3 -> "En secundaria el grado solo puede ser 1, 2 o 3."
                e.grupo !in GRUPOS -> "El grupo debe ser una letra de la A a la F."
                e.plantelId <= 0 -> "Elige la escuela."
                e.curp.isEmpty() -> Curp.MENSAJE_OBLIGATORIA
                !Curp.esValida(e.curp) -> Curp.MENSAJE_FORMATO
                Curp.fechaNacimiento(e.curp)?.let { it != nacimiento } == true -> "La fecha de nacimiento no coincide con la CURP."
                else -> Curp.problemaEdad(e.edad, nacimiento, hoy)
            }
        }
    }
}
