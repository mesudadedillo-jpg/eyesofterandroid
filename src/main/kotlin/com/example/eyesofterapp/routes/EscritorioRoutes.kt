package com.example.eyesofterapp.routes

import com.example.eyesofterapp.Servicios
import com.example.eyesofterapp.model.AlumnoEscritorioDto
import com.example.eyesofterapp.model.EquipoEscritorioDto
import com.example.eyesofterapp.model.EscuelaEscritorioDto
import com.example.eyesofterapp.model.GrupoEscritorioDto
import com.example.eyesofterapp.repos.ExpedienteRepository
import com.example.eyesofterapp.plugins.SesionEscritorio
import com.example.eyesofterapp.plugins.validarEscritorio
import com.example.eyesofterapp.model.IncidenciaEscritorioDto
import com.example.eyesofterapp.model.TamizajeEntradaDto
import com.example.eyesofterapp.model.TamizajeRecibidoDto
import com.example.eyesofterapp.repos.NotificacionRepository
import com.example.eyesofterapp.repos.ResultadoIngesta
import com.example.eyesofterapp.repos.RolesIdentity
import com.example.eyesofterapp.repos.Semaforos
import com.example.eyesofterapp.repos.TamizajeEntrante
import com.example.eyesofterapp.repos.TipoNotificacion
import com.example.eyesofterapp.repos.UsuarioRepository
import com.example.eyesofterapp.repos.aBase
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import com.example.eyesofterapp.model.AlumnoAltaEscritorioDto
import com.example.eyesofterapp.model.AlumnoAltaRespuestaDto
import com.example.eyesofterapp.repos.AlumnoEntrante
import com.example.eyesofterapp.repos.Curp
import com.example.eyesofterapp.repos.ResultadoAlta
import com.example.eyesofterapp.repos.TutorEntrante
import java.time.LocalDate
import java.time.Period

private val AGUDEZA = Regex("^20/\\d{1,3}$")
private val TELEFONO = Regex("^\\d{10}$")
private val CORREO = Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")

/**
 * API del sistema de escritorio EYESOFTER (C-RFN-02, C-RI-01).
 *
 * Ya NO hay una clave compartida: cualquiera que instalara el escritorio con esa clave podía
 * buscar a todos los alumnos. Ahora cada equipo se VINCULA (ver [vinculacionRoutes]) con la
 * cuenta del portal de alguien de Dirección o Enfermería, y manda
 * `Authorization: Bearer <token del equipo>`.
 *
 *  POST /api/escritorio/tamizajes    Un resultado. Idempotente por folio: el escritorio puede
 *                                    reintentar sin miedo a duplicar (C-RFNN-03).
 *  POST /api/escritorio/incidencias  El escritorio avisa que lleva tiempo sin poder sincronizar:
 *                                    se alerta a Enfermería (C-RFNN-03).
 *  POST /api/escritorio/alumnos     Registrar en el portal al alumno capturado en el escritorio (por
 *                                    CURP; el tutor es opcional). Si ya existe, solo completa CURP/tutor.
 *  GET  /api/escritorio/alumnos?q=   Buscar (mín. 3 letras) para validar la matrícula. Solo alumnos de
 *                                    las escuelas de la cuenta que vinculó el equipo (C-RE-01).
 *  GET  /api/escritorio/equipo       ¿Sigue vinculado? ¿Quién lo autorizó?
 */
fun Route.escritorioRoutes(servicios: Servicios) {
    post("/api/escritorio/tamizajes") {
        val equipo = call.equipoVinculado(servicios) ?: return@post
        val e = call.receive<TamizajeEntradaDto>()
        val semaforo = aBase(e.semaforo, Semaforos.TODOS)
        val fecha = runCatching { LocalDate.parse(e.fecha.trim()) }.getOrNull()
        val hoy = com.example.eyesofterapp.repos.ExpedienteRepository.hoy(servicios.reloj())
        val od = e.agudezaOjoDerecho?.trim()?.ifBlank { null }
        val oi = e.agudezaOjoIzquierdo?.trim()?.ifBlank { null }
        val curp = Curp.normalizar(e.curp).ifBlank { null }
        val problema = when {
            e.folio.isBlank() || e.folio.trim().length > 40 -> "folio es obligatorio (hasta 40 caracteres)"
            e.matricula.isBlank() && curp == null -> "matricula o curp es obligatoria"
            e.matricula.isBlank() && !Curp.esValida(curp) -> Curp.MENSAJE_FORMATO
            semaforo == null -> "semaforo debe ser VERDE, AMARILLO o ROJO"
            fecha == null -> "fecha debe tener el formato AAAA-MM-DD"
            fecha.isAfter(hoy.plusDays(1)) -> "La fecha del tamizaje no puede ser futura"
            od != null && !AGUDEZA.matches(od) -> "agudezaOjoDerecho debe tener el formato 20/NN"
            oi != null && !AGUDEZA.matches(oi) -> "agudezaOjoIzquierdo debe tener el formato 20/NN"
            (e.observaciones?.length ?: 0) > 500 -> "observaciones no puede pasar de 500 caracteres"
            else -> null
        }
        if (problema != null) {
            call.error(HttpStatusCode.BadRequest, problema)
            return@post
        }
        // Sin matrícula: se busca por CURP entre los alumnos de las escuelas del equipo.
        val matricula = e.matricula.trim().ifBlank { servicios.altaAlumnos.matriculaPorCurp(curp!!, equipo.usuario.alcance) }
        if (matricula == null) {
            call.error(HttpStatusCode.UnprocessableEntity,
                "No hay ningún alumno con la CURP $curp en las escuelas de este equipo. Regístralo (POST /api/escritorio/alumnos) y vuelve a enviar.", "ALUMNO_DESCONOCIDO")
            return@post
        }
        val r = servicios.expedientes.ingestar(
            TamizajeEntrante(e.folio.trim(), matricula, fecha!!, semaforo!!, od, oi, e.observaciones?.trim()?.ifBlank { null }),
            servicios.reloj(),
            enviadoPor = equipo.usuario.email,
            // El equipo hereda las escuelas de la cuenta que lo vinculó (C-RE-01).
            alcance = equipo.usuario.alcance,
        )
        when (r) {
            is ResultadoIngesta.Duplicado -> call.respond(HttpStatusCode.OK, TamizajeRecibidoDto(r.tamizajeId.toString(), r.casoId, duplicado = true))
            is ResultadoIngesta.AlumnoDesconocido -> call.error(HttpStatusCode.UnprocessableEntity,
                "No hay ningún alumno con la matrícula ${r.matricula} en las escuelas de este equipo. Regístralo en el portal y vuelve a enviar.", "ALUMNO_DESCONOCIDO")
            is ResultadoIngesta.MatriculaAmbigua -> call.error(HttpStatusCode.Conflict,
                "La matrícula ${r.matricula} existe en más de una de las escuelas de este equipo. Vincula el equipo con una cuenta de una sola escuela.", "MATRICULA_AMBIGUA")
            is ResultadoIngesta.Registrado -> {
                servicios.despachador.despertar()
                call.respond(HttpStatusCode.Created, TamizajeRecibidoDto(r.tamizajeId.toString(), r.casoId, r.casoFolio, r.tutoresAvisados, duplicado = false))
            }
        }
    }

    post("/api/escritorio/incidencias") {
        val equipo = call.equipoVinculado(servicios) ?: return@post
        val e = call.receive<IncidenciaEscritorioDto>()
        val mensaje = e.mensaje.trim().take(300)
        if (mensaje.isBlank()) {
            call.error(HttpStatusCode.BadRequest, "mensaje es obligatorio")
            return@post
        }
        val ahora = servicios.reloj()
        val nombreEquipo = equipo.equipo.ifBlank { e.equipo?.trim()?.take(60).orEmpty() }
        val texto = "El sistema de escritorio${nombreEquipo.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""} no ha podido enviar ${e.pendientes} tamizaje(s)" +
            (e.desde?.let { " desde $it" } ?: "") + ": $mensaje"
        val avisados = servicios.db.transaccion { c ->
            // Solo la Enfermería de las escuelas del equipo.
            val ids = UsuarioRepository.idsConRolEnPlanteles(c, RolesIdentity.ENFERMERIA, equipo.usuario.alcance)
            ids.forEach { NotificacionRepository.crearEn(c, it, TipoNotificacion.ALERTA_ENFERMERIA, "Falla de sincronización", texto, mapOf("ruta" to "seguimiento"), ahora) }
            com.example.eyesofterapp.repos.Auditoria.registrarEn(c, equipo.usuario.email, "FALLA_SINCRONIZACION", detalle = texto, ip = call.ip(), origen = "escritorio", exito = false,
                plantelId = equipo.usuario.planteles.singleOrNull())
            ids.size
        }
        servicios.despachador.despertar()
        call.respond(HttpStatusCode.Created, mapOf("enfermeriaAvisada" to avisados))
    }

    post("/api/escritorio/alumnos") {
        val equipo = call.equipoVinculado(servicios) ?: return@post
        val e = call.receive<AlumnoAltaEscritorioDto>()
        val curp = Curp.normalizar(e.curp)
        val fechaCurp = Curp.fechaNacimiento(curp)
        val fecha = e.fechaNacimiento?.trim()?.ifBlank { null }?.let { runCatching { LocalDate.parse(it) }.getOrNull() } ?: fechaCurp
        val nivel = listOf("Primaria", "Secundaria").firstOrNull { it.equals(e.nivel.trim(), ignoreCase = true) }
        val grupo = e.grupo.trim().uppercase()
        val matricula = e.matricula?.trim()?.uppercase()?.ifBlank { null }
        val hoy = ExpedienteRepository.hoy(servicios.reloj())
        val t = e.tutor?.let {
            TutorEntrante(it.nombre.trim(), it.apellidos.trim(), it.telefono.filter(Char::isDigit), it.correo?.trim()?.lowercase()?.ifBlank { null },
                it.parentesco?.trim()?.ifBlank { null }?.take(30) ?: "Tutor")
        }
        // Mismas reglas que el formulario del portal (Models/Alumno.cs y Models/Tutor.cs).
        val problema = when {
            !Curp.esValida(curp) -> Curp.MENSAJE_FORMATO
            e.nombre.trim().length !in 2..80 -> "El nombre debe tener entre 2 y 80 caracteres."
            e.apellidos.trim().length !in 2..100 -> "Los apellidos deben tener entre 2 y 100 caracteres."
            fecha == null -> "fechaNacimiento debe tener el formato AAAA-MM-DD"
            fechaCurp != null && fecha != fechaCurp -> "La fecha de nacimiento no coincide con la CURP (la CURP dice $fechaCurp)."
            Period.between(fecha, hoy).years !in 5..17 -> "La edad del alumno debe estar entre 5 y 17 años."
            nivel == null -> "nivel debe ser Primaria o Secundaria"
            e.grado !in 1..(if (nivel == "Secundaria") 3 else 6) -> "El grado no corresponde al nivel."
            !Regex("^[A-F]$").matches(grupo) -> "El grupo debe ser una letra de la A a la F."
            t != null && (t.nombre.length !in 2..80 || t.apellidos.length !in 2..100) -> "Escribe nombre y apellidos del tutor."
            t != null && !TELEFONO.matches(t.telefono) -> "El teléfono del tutor debe tener 10 dígitos."
            t?.correo != null && (t.correo.length > 120 || !CORREO.matches(t.correo)) -> "El correo del tutor no es válido."
            else -> null
        }
        if (problema != null) {
            call.error(HttpStatusCode.BadRequest, problema)
            return@post
        }
        val r = servicios.altaAlumnos.registrar(
            AlumnoEntrante(curp, e.nombre.trim(), e.apellidos.trim(), fecha!!, nivel!!, e.grado, grupo, e.usaLentes, matricula, e.plantelId, t),
            equipo.usuario.alcance, equipo.usuario.email,
        )
        when (r) {
            ResultadoAlta.DeOtraEscuela -> call.error(HttpStatusCode.Conflict,
                "Esa CURP ya está registrada en otra escuela. Si el alumno se cambió, pide a esa escuela que lo dé de baja.", "CURP_EN_OTRA_ESCUELA")
            ResultadoAlta.EscuelaAmbigua -> call.error(HttpStatusCode.Conflict,
                "La cuenta de este equipo ve varias escuelas: indica plantelId o vincula el equipo con una cuenta de una sola escuela.", "ESCUELA_AMBIGUA")
            ResultadoAlta.MatriculaInvalida -> call.error(HttpStatusCode.BadRequest,
                "La matrícula debe tener de 6 a 12 letras mayúsculas o números. Déjala vacía para que se genere sola.")
            ResultadoAlta.MatriculaOcupada -> call.error(HttpStatusCode.Conflict,
                "La matrícula $matricula ya es de otro alumno en esta escuela. Déjala vacía para que se genere sola.", "MATRICULA_OCUPADA")
            is ResultadoAlta.Listo -> {
                val alumno = servicios.expedientes.alumnoEscritorio(r.alumnoId)!!
                call.respond(if (r.creado) HttpStatusCode.Created else HttpStatusCode.OK, AlumnoAltaRespuestaDto(alumno.toDto(), r.creado, r.tutorAsignado))
            }
        }
    }

    get("/api/escritorio/alumnos") {
        val equipo = call.equipoVinculado(servicios) ?: return@get
        val q = call.request.queryParameters["q"]?.trim().orEmpty()
        if (q.length < 3) {
            call.error(HttpStatusCode.BadRequest, "Escribe al menos 3 letras del nombre o de la matrícula para buscar.")
            return@get
        }
        val lista = servicios.expedientes.alumnos(q.take(80), equipo.usuario.alcance)
        servicios.auditoria.registrar(equipo.usuario.email, "BUSCAR_ALUMNOS", detalle = "Equipo ${equipo.equipo}: \"${q.take(80)}\" (${lista.size} resultado(s))",
            ip = call.ip(), origen = "escritorio", plantelId = equipo.usuario.planteles.singleOrNull())
        call.respond(lista.map { it.toDto() })
    }

    /** Grupos de la escuela y cuántos ya pasaron el tamizaje en el ciclo (desde el 1 de agosto). */
    get("/api/escritorio/grupos") {
        val equipo = call.equipoVinculado(servicios) ?: return@get
        val hoy = ExpedienteRepository.hoy(servicios.reloj())
        val inicioCiclo = if (hoy.monthValue >= 8) LocalDate.of(hoy.year, 8, 1) else LocalDate.of(hoy.year - 1, 8, 1)
        val grupos = servicios.expedientes.grupos(equipo.usuario.alcance, inicioCiclo)
        call.respond(grupos.map { GrupoEscritorioDto(it.nivel, it.grado, it.grupo, it.alumnos, it.evaluados) })
    }

    /** Lista de un grupo para la jornada de tamizaje: el escritorio pasa a los alumnos uno por uno. */
    get("/api/escritorio/grupo") {
        val equipo = call.equipoVinculado(servicios) ?: return@get
        val p = call.request.queryParameters
        val nivel = p["nivel"]?.trim().orEmpty()
        val grado = p["grado"]?.toIntOrNull()
        val grupo = p["grupo"]?.trim().orEmpty()
        if (nivel.isEmpty() || grado == null || grupo.isEmpty() || grupo.length > 5) {
            call.error(HttpStatusCode.BadRequest, "Indica nivel, grado y grupo (por ejemplo Primaria, 3, B).")
            return@get
        }
        val lista = servicios.expedientes.grupo(nivel.take(30), grado, grupo, equipo.usuario.alcance)
        servicios.auditoria.registrar(equipo.usuario.email, "VER_GRUPO", detalle = "Equipo ${equipo.equipo}: $nivel $grado° $grupo (${lista.size} alumno(s))",
            ip = call.ip(), origen = "escritorio", plantelId = equipo.usuario.planteles.singleOrNull())
        call.respond(lista.map { it.toDto() })
    }

    get("/api/escritorio/equipo") {
        val equipo = call.equipoVinculado(servicios) ?: return@get
        val escuelas = servicios.expedientes.escuelas(equipo.usuario.alcance).map { EscuelaEscritorioDto(it.id, it.nombre, it.alumnos) }
        call.respond(EquipoEscritorioDto(equipo.equipo, equipo.usuario.email, equipo.usuario.nombre, equipo.usuario.rolApp, escuelas))
    }
}

/**
 * El equipo que llama, si está vinculado y la cuenta que lo autorizó sigue activa, sigue
 * siendo de Dirección/Enfermería y no cambió su contraseña. Si no, responde 401 y lo anota.
 */
private suspend fun ApplicationCall.equipoVinculado(servicios: Servicios): SesionEscritorio? {
    val token = request.headers[HttpHeaders.Authorization]?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }?.substring(7)?.trim()
    val sesion = servicios.tokens.validarEscritorio(token, servicios.usuarios)
    if (sesion == null) {
        servicios.auditoria.registrar("escritorio", "ACCESO_DENEGADO",
            detalle = if (token.isNullOrBlank()) "Equipo sin vincular" else "Token de equipo inválido o revocado", ip = ip(), origen = "escritorio", exito = false)
        error(HttpStatusCode.Unauthorized, "Este equipo no está vinculado o su vinculación ya no es válida. Vincúlalo en Configuración → Conexión con EYESOFTER Suite.",
            "EQUIPO_NO_VINCULADO")
    }
    return sesion
}

private fun ExpedienteRepository.AlumnoEscritorio.toDto() = AlumnoEscritorioDto(
    matricula, nombre, apellidos, nivel, grado, grupo, fechaNacimiento?.toString(), usaLentes,
    tutorNombre, tutorTelefono, tutorCorreo, tutorParentesco, ultimoTamizaje?.toString(), ultimoSemaforo, casoAbierto, accesoApp, curp,
)
