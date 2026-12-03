package com.example.eyesofterapp.routes

import com.example.eyesofterapp.Servicios
import com.example.eyesofterapp.model.CodigoEnviadoDto
import com.example.eyesofterapp.model.CorreoDto
import com.example.eyesofterapp.model.MensajeDto
import com.example.eyesofterapp.model.RegistroTutorDto
import com.example.eyesofterapp.model.SolicitudAlumnoEntradaDto
import com.example.eyesofterapp.model.VerificarCorreoDto
import com.example.eyesofterapp.plugins.sesion
import com.example.eyesofterapp.repos.SolicitudAlumnoRepository
import com.example.eyesofterapp.repos.ZONA_MX
import com.example.eyesofterapp.seguridad.RegistroTutores
import com.example.eyesofterapp.seguridad.VerificacionCorreo
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post

/**
 * Registro de tutores desde la app (SIN sesión). Contrato: eyesofterweb/docs/REGISTRO_TUTORES.md.
 *  GET  /api/registro/planteles  → escuelas activas para elegir
 *  POST /api/registro            → crea la cuenta (rol Tutor) y manda el código. 201 siempre igual.
 *  POST /api/registro/verificar  → confirma el correo con el código
 *  POST /api/registro/reenviar   → botón "Reenviar código". 200 siempre igual.
 *
 * Van dentro de rateLimit(LIMITE_ACCESO), igual que las de /api/recuperar.
 */
fun Route.registroRoutes(servicios: Servicios) {
    get("/api/registro/planteles") {
        call.respond(servicios.registro.planteles())
    }

    post("/api/registro") {
        val e = call.receive<RegistroTutorDto>()
        val problema = servicios.registro.registrar(e, call.ip())
        if (problema != null) {
            call.error(HttpStatusCode.BadRequest, problema, "DATOS_INVALIDOS")
            return@post
        }
        // MISMA respuesta exista o no ya la cuenta: no se revela quién está registrado.
        val correo = RegistroTutores.limpiar(e).correo
        call.respond(
            HttpStatusCode.Created,
            CodigoEnviadoDto("Te enviamos un código de 6 dígitos a $correo.", VerificacionCorreo.SEGUNDOS_ENTRE_CODIGOS.toInt())
        )
    }

    post("/api/registro/verificar") {
        val e = call.receive<VerificarCorreoDto>()
        if (e.correo.isBlank() || e.codigo.isBlank()) {
            call.error(HttpStatusCode.BadRequest, "Escribe tu correo y el código de 6 dígitos.", "DATOS_INVALIDOS")
            return@post
        }
        val r = servicios.verificacion.verificar(e.correo, e.codigo, call.ip())
        if (r.exito) call.respond(MensajeDto("Tu correo quedó confirmado."))
        else call.error(HttpStatusCode.BadRequest, r.mensaje ?: "No se pudo confirmar tu correo.", r.clave)
    }

    post("/api/registro/reenviar") {
        val correo = call.receive<CorreoDto>().correo
        // Si la cuenta existe y le falta confirmar, se manda (si el límite lo permite). Si no, nada.
        servicios.verificacion.buscarPendiente(correo)?.let { servicios.verificacion.enviar(it, call.ip()) }
        call.respond(
            CodigoEnviadoDto(
                "Si la cuenta necesita confirmar su correo, te enviamos un código nuevo.",
                VerificacionCorreo.SEGUNDOS_ENTRE_CODIGOS.toInt()
            )
        )
    }
}

/**
 * Alta de alumnos que pide el tutor (CON sesión de tutor).
 *  GET  /api/solicitudes-alumno  → sus solicitudes, la más nueva primero
 *  POST /api/solicitudes-alumno  → nueva solicitud "Pendiente" + aviso a Dirección de esa escuela
 *
 * El tutor_id sale SIEMPRE de la sesión, nunca del cuerpo: un tutor no puede pedir
 * altas a nombre de otro.
 */
fun Route.solicitudesAlumnoRoutes(servicios: Servicios) {
    get("/api/solicitudes-alumno") {
        val s = call.sesion()
        if (!s.esTutor) { call.error(HttpStatusCode.Forbidden, "Solo los tutores pueden dar de alta a sus alumnos desde la app."); return@get }
        if (!call.exigirConsentimiento(servicios, s)) return@get
        call.respond(servicios.solicitudesAlumno.delTutor(s.tutorId!!))
    }

    post("/api/solicitudes-alumno") {
        val s = call.sesion()
        if (!s.esTutor) { call.error(HttpStatusCode.Forbidden, "Solo los tutores pueden dar de alta a sus alumnos desde la app."); return@post }
        if (!call.exigirConsentimiento(servicios, s)) return@post

        val e = SolicitudAlumnoRepository.limpiar(call.receive<SolicitudAlumnoEntradaDto>())
        val ahora = servicios.reloj()
        val hoy = ahora.atZone(ZONA_MX).toLocalDate()
        val problema = SolicitudAlumnoRepository.validar(e, hoy)
            ?: if (!servicios.solicitudesAlumno.plantelActivo(e.plantelId)) "Elige una escuela de la lista." else null
        if (problema != null) {
            call.error(HttpStatusCode.BadRequest, problema, "DATOS_INVALIDOS")
            return@post
        }

        val creada = servicios.solicitudesAlumno.crear(
            s.tutorId!!, s.usuario.nombre, s.email, e, SolicitudAlumnoRepository.fecha(e.fechaNacimiento)!!, call.ip(), ahora
        )
        if (creada == null) {
            call.error(
                HttpStatusCode.TooManyRequests,
                "Ya tienes ${SolicitudAlumnoRepository.MAX_PENDIENTES} solicitudes en revisión. Espera a que la escuela las revise.",
                "DEMASIADAS_SOLICITUDES"
            )
            return@post
        }
        // La notificación ya quedó en la bandeja; se despierta al despachador para que salga ya.
        servicios.despachador.despertar()
        call.respond(HttpStatusCode.Created, creada)
    }
}
