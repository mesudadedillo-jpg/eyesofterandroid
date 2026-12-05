package com.example.eyesofterapp.routes

import com.example.eyesofterapp.Servicios
import com.example.eyesofterapp.model.CambiarAccesoHijoDto
import com.example.eyesofterapp.model.CuentaHijoDto
import com.example.eyesofterapp.plugins.sesion
import com.example.eyesofterapp.seguridad.AccesoHijos
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put

/**
 * El tutor decide cómo entra cada hijo a la app (ver seguridad/AccesoHijos.kt). A un menor nunca se
 * le pide correo ni teléfono. Solo para tutores (403 a los demás) y solo sobre SUS hijos (404).
 *
 *  GET    /api/hijos/acceso                 Cada hijo: con la cuenta del tutor, usuario propio o nada
 *  PUT    /api/hijos/{id}/acceso            {"conCuentaTutor": true}
 *  POST   /api/hijos/{id}/cuenta            {"usuario": "ximena.olvera27", "password": "..."}
 *  POST   /api/hijos/{id}/cuenta/password   {"password": "..."}  (la olvidó: no tiene correo)
 *  DELETE /api/hijos/{id}/cuenta            Quita su cuenta propia (sus resultados se conservan)
 */
fun Route.hijosRoutes(servicios: Servicios) {
    val acceso = servicios.accesoHijos

    suspend fun ApplicationCall.tutorId(): Int? {
        val s = sesion()
        val id = s.tutorId?.takeIf { s.esTutor }
        if (id == null) error(HttpStatusCode.Forbidden, "Solo el tutor puede decidir cómo entran sus hijos a la app.", "SOLO_TUTOR")
        return id
    }

    fun ApplicationCall.alumnoId(): Int? = parameters["id"]?.toIntOrNull()

    suspend fun ApplicationCall.responder(r: AccesoHijos.Resultado, exito: suspend () -> Any) = when (r) {
        AccesoHijos.Resultado.Hecho -> respond(exito())
        AccesoHijos.Resultado.NoEsSuHijo -> error(HttpStatusCode.NotFound, "Alumno no encontrado")
        is AccesoHijos.Resultado.Error -> error(HttpStatusCode.BadRequest, r.mensaje)
    }

    get("/api/hijos/acceso") {
        val tutorId = call.tutorId() ?: return@get
        call.respond(acceso.listar(tutorId))
    }

    put("/api/hijos/{id}/acceso") {
        val tutorId = call.tutorId() ?: return@put
        val id = call.alumnoId() ?: return@put call.error(HttpStatusCode.NotFound, "Alumno no encontrado")
        val e = call.receive<CambiarAccesoHijoDto>()
        if (!acceso.cambiarConTutor(tutorId, id, e.conCuentaTutor, call.sesion().email, call.ip()))
            return@put call.error(HttpStatusCode.NotFound, "Alumno no encontrado")
        call.respond(acceso.listar(tutorId).first { it.alumnoId == id })
    }

    post("/api/hijos/{id}/cuenta") {
        val tutorId = call.tutorId() ?: return@post
        val id = call.alumnoId() ?: return@post call.error(HttpStatusCode.NotFound, "Alumno no encontrado")
        val e = call.receive<CuentaHijoDto>()
        call.responder(acceso.crearCuenta(tutorId, id, e.usuario, e.password, call.sesion().email, call.ip())) {
            acceso.listar(tutorId).first { it.alumnoId == id }
        }
    }

    post("/api/hijos/{id}/cuenta/password") {
        val tutorId = call.tutorId() ?: return@post
        val id = call.alumnoId() ?: return@post call.error(HttpStatusCode.NotFound, "Alumno no encontrado")
        val e = call.receive<CuentaHijoDto>()
        call.responder(acceso.cambiarPassword(tutorId, id, e.password, call.sesion().email, call.ip())) { mapOf("ok" to true) }
    }

    delete("/api/hijos/{id}/cuenta") {
        val tutorId = call.tutorId() ?: return@delete
        val id = call.alumnoId() ?: return@delete call.error(HttpStatusCode.NotFound, "Alumno no encontrado")
        call.responder(acceso.quitarCuenta(tutorId, id, call.sesion().email, call.ip())) {
            acceso.listar(tutorId).first { it.alumnoId == id }
        }
    }
}
