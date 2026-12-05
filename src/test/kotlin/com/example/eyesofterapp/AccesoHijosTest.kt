package com.example.eyesofterapp

import com.example.eyesofterapp.model.AccesoHijoDto
import com.example.eyesofterapp.model.AlumnoEscritorioDto
import com.example.eyesofterapp.model.BandejaDto
import com.example.eyesofterapp.model.CambiarAccesoHijoDto
import com.example.eyesofterapp.model.CuentaHijoDto
import com.example.eyesofterapp.model.LoginResponseDto
import com.example.eyesofterapp.model.PerfilEntradaDto
import com.example.eyesofterapp.model.TamizajeDto
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A un menor no se le pide correo: entra con la cuenta de su tutor (eligiendo el perfil al iniciar
 * sesión) o con su propia cuenta de usuario y contraseña que crea el tutor.
 * Datos de Soporte.kt: María (tutor 1) tiene a Ana (alumna 1, ya con cuenta) y a Sofía (alumna 3).
 */
class AccesoHijosTest {
    private val servicios = serviciosPrueba()

    init { BasePrueba.reiniciar() }

    private suspend fun HttpClient.perfil(token: String, alumnoId: Int?) = post("/api/login/perfil") {
        bearerAuth(token); contentType(ContentType.Application.Json); setBody(PerfilEntradaDto(alumnoId))
    }

    private suspend fun HttpClient.compartir(token: String, alumnoId: Int, activar: Boolean) = put("/api/hijos/$alumnoId/acceso") {
        bearerAuth(token); contentType(ContentType.Application.Json); setBody(CambiarAccesoHijoDto(activar))
    }

    @Test
    fun hijoEntraConLaCuentaDelTutor() = testApplication {
        val client = servidor(servicios)
        val tutor = client.tokenDe("tutor@eyesofter.mx")
        // Sin hijos que compartan, el login no ofrece perfiles.
        assertTrue(client.login("tutor@eyesofter.mx").body<LoginResponseDto>().user.perfiles.isEmpty())

        assertEquals(HttpStatusCode.OK, client.compartir(tutor, 3, true).status)
        val login = client.login("tutor@eyesofter.mx").body<LoginResponseDto>()
        assertEquals(listOf(3), login.user.perfiles.map { it.alumnoId })

        val r = client.perfil(login.token, 3)
        assertEquals(HttpStatusCode.OK, r.status)
        val hijo = r.body<LoginResponseDto>()
        assertEquals("ALUMNO", hijo.user.role)
        assertTrue(hijo.user.perfilAlumno)
        assertEquals("Sofía López", hijo.user.fullName)

        // Como Sofía: solo sus resultados, sin la bandeja del tutor y sin lo del tutor.
        val tamizajes = client.get("/api/tamizajes") { bearerAuth(hijo.token) }.body<List<TamizajeDto>>()
        assertTrue(tamizajes.all { it.alumnoId == 3 })
        val bandeja = client.get("/api/notificaciones") { bearerAuth(hijo.token) }.body<BandejaDto>()
        assertTrue(bandeja.notificaciones.isEmpty())
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/hijos/acceso") { bearerAuth(hijo.token) }.status)
        assertEquals(HttpStatusCode.Forbidden, client.perfil(hijo.token, 3).status)
        assertEquals(1, BasePrueba.cuenta("select count(*) from auditoria where accion = 'ENTRAR_COMO_ALUMNO'"))

        // Si el tutor lo quita, esa sesión deja de servir.
        client.compartir(tutor, 3, false)
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/tamizajes") { bearerAuth(hijo.token) }.status)
    }

    @Test
    fun noSePuedeEntrarComoUnAlumnoAjeno() = testApplication {
        val client = servidor(servicios)
        val tutor = client.tokenDe("tutor@eyesofter.mx")
        assertEquals(HttpStatusCode.Forbidden, client.perfil(tutor, 3).status) // no comparte todavía
        assertEquals(HttpStatusCode.Forbidden, client.perfil(tutor, 2).status) // es hijo de otro tutor
        assertEquals(HttpStatusCode.NotFound, client.compartir(tutor, 2, true).status)
        assertEquals(HttpStatusCode.Forbidden, client.compartir(client.tokenDe("enfermeria@eyesofter.mx"), 3, true).status)
    }

    @Test
    fun cuentaPropiaSinCorreo() = testApplication {
        val client = servidor(servicios)
        val tutor = client.tokenDe("tutor@eyesofter.mx")
        val lista = client.get("/api/hijos/acceso") { bearerAuth(tutor) }.body<List<AccesoHijoDto>>()
        assertEquals(setOf(1, 3), lista.map { it.alumnoId }.toSet())
        assertTrue(lista.first { it.alumnoId == 3 }.sugerencia.startsWith("sofia.lopez"))

        val crear = client.post("/api/hijos/3/cuenta") {
            bearerAuth(tutor); contentType(ContentType.Application.Json); setBody(CuentaHijoDto("Sofia.Lopez10", "Ojos2026!a"))
        }
        assertEquals(HttpStatusCode.OK, crear.status)
        assertEquals("sofia.lopez10", crear.body<AccesoHijoDto>().usuarioPropio)
        assertNull(BasePrueba.consulta("select email from asp_net_users where user_name = 'sofia.lopez10'") { it.getString(1) })

        // Entra con su usuario, sin correo.
        val login = client.login("sofia.lopez10", "Ojos2026!a")
        assertEquals(HttpStatusCode.OK, login.status)
        assertEquals("ALUMNO", login.body<LoginResponseDto>().user.role)
        assertEquals("sofia.lopez10", login.body<LoginResponseDto>().user.username)

        // Una sola cuenta por alumno; usuarios inválidos o de otro tutor no.
        assertEquals(HttpStatusCode.BadRequest, client.post("/api/hijos/3/cuenta") {
            bearerAuth(tutor); contentType(ContentType.Application.Json); setBody(CuentaHijoDto("sofia.otra", "Ojos2026!a"))
        }.status)
        assertEquals(HttpStatusCode.BadRequest, client.post("/api/hijos/3/cuenta") {
            bearerAuth(tutor); contentType(ContentType.Application.Json); setBody(CuentaHijoDto("sofia@correo.mx", "Ojos2026!a"))
        }.status)
        assertEquals(HttpStatusCode.NotFound, client.post("/api/hijos/3/cuenta/password") {
            bearerAuth(client.tokenDe("tutor2@eyesofter.mx")); contentType(ContentType.Application.Json); setBody(CuentaHijoDto(password = "Otra2026!b"))
        }.status)

        // La olvidó: el tutor le pone otra.
        assertEquals(HttpStatusCode.OK, client.post("/api/hijos/3/cuenta/password") {
            bearerAuth(tutor); contentType(ContentType.Application.Json); setBody(CuentaHijoDto(password = "Nueva2026!b"))
        }.status)
        assertEquals(HttpStatusCode.Unauthorized, client.login("sofia.lopez10", "Ojos2026!a").status)
        assertEquals(HttpStatusCode.OK, client.login("sofia.lopez10", "Nueva2026!b").status)

        // Enfermería ve en el escritorio cómo entra cada alumno.
        val grupo = client.get("/api/escritorio/grupo?nivel=Primaria&grado=2&grupo=A") { bearerAuth(servicios.tokenEscritorio()) }
            .body<List<AlumnoEscritorioDto>>()
        assertEquals("CUENTA_PROPIA", grupo.first { it.nombre == "Sofía" }.accesoApp)

        // Quitar la cuenta.
        assertEquals(HttpStatusCode.OK, client.delete("/api/hijos/3/cuenta") { bearerAuth(tutor) }.status)
        assertEquals(HttpStatusCode.Unauthorized, client.login("sofia.lopez10", "Nueva2026!b").status)
    }
}
