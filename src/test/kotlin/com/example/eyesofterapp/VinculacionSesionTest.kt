package com.example.eyesofterapp

import com.example.eyesofterapp.model.AlumnoEscritorioDto
import com.example.eyesofterapp.model.VinculacionEntradaDto
import com.example.eyesofterapp.model.VinculacionEstadoDto
import io.ktor.client.call.body
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** POST /api/escritorio/vinculaciones/sesion: vincular el equipo con la sesión ya abierta en el escritorio. */
class VinculacionSesionTest {
    private val servicios = serviciosPrueba()

    init { BasePrueba.reiniciar() }

    private suspend fun io.ktor.client.HttpClient.vincularConSesion(token: String?) =
        post("/api/escritorio/vinculaciones/sesion") {
            token?.let { bearerAuth(it) }
            contentType(ContentType.Application.Json)
            setBody(VinculacionEntradaDto("Enfermería PC2"))
        }

    @Test
    fun enfermeriaConEscuelaVinculaYElEquipoYaVeAlumnos() = testApplication {
        val client = servidor(servicios)
        val r = client.vincularConSesion(client.tokenDe("enfermeria@eyesofter.mx"))
        assertEquals(HttpStatusCode.OK, r.status)
        val v = r.body<VinculacionEstadoDto>()
        assertEquals("APROBADA", v.estado)
        assertEquals("enfermeria@eyesofter.mx", v.usuario)
        val alumnos = client.get("/api/escritorio/alumnos?q=Ana") { bearerAuth(v.token!!) }
        assertEquals(HttpStatusCode.OK, alumnos.status)
        assertTrue(alumnos.body<List<AlumnoEscritorioDto>>().isNotEmpty())
        assertEquals(1, BasePrueba.cuenta("select count(*) from auditoria where accion = 'VINCULAR_EQUIPO' and exito"))
    }

    @Test
    fun sinSesionTutorOGlobalNoVinculan() = testApplication {
        val client = servidor(servicios)
        assertEquals(HttpStatusCode.Unauthorized, client.vincularConSesion(null).status)
        assertEquals(HttpStatusCode.Forbidden, client.vincularConSesion(client.tokenDe("tutor@eyesofter.mx")).status)
        val global = client.vincularConSesion(client.tokenDe("global@eyesofter.mx"))
        assertEquals(HttpStatusCode.Forbidden, global.status)
        assertTrue(global.bodyAsText().contains("ADMINISTRADOR_GLOBAL"))
        // Un token de equipo no sirve para pedir otro.
        val equipo = servicios.tokenEscritorio()
        assertEquals(HttpStatusCode.Unauthorized, client.vincularConSesion(equipo).status)
    }
}
