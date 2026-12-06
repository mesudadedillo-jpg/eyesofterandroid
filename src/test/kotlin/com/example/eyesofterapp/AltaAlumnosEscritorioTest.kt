package com.example.eyesofterapp

import com.example.eyesofterapp.model.AlumnoAltaEscritorioDto
import com.example.eyesofterapp.model.AlumnoAltaRespuestaDto
import com.example.eyesofterapp.model.AlumnoEscritorioDto
import com.example.eyesofterapp.model.TamizajeEntradaDto
import com.example.eyesofterapp.model.TamizajeRecibidoDto
import com.example.eyesofterapp.model.TutorAltaEscritorioDto
import com.example.eyesofterapp.repos.Curp
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Alta de alumnos desde el escritorio: CURP obligatoria, tutor opcional y se asigna después.
 * Mismas reglas que el portal (Models/Alumno.cs).
 */
class AltaAlumnosEscritorioTest {
    private val servicios = serviciosPrueba(RelojFalso())
    private val token: String by lazy { kotlinx.coroutines.runBlocking { servicios.tokenEscritorio() } }
    private val hoy = LocalDate.now(ZoneId.of("America/Mexico_City")).toString()
    /** Años cumplidos hoy (en México) por quien nació en [fecha]. */
    private fun edad(fecha: String) = java.time.Period.between(LocalDate.parse(fecha), LocalDate.now(ZoneId.of("America/Mexico_City"))).years

    private val lucia = AlumnoAltaEscritorioDto(
        curp = "RUPL170823MHGZRCA4", nombre = "Lucía", apellidos = "Ruiz Pérez", nivel = "Primaria", grado = 3, grupo = "a",
        edad = edad("2017-08-23"),
    )
    private val laura = TutorAltaEscritorioDto("Laura", "Ruiz Pérez", "771 123 4567", parentesco = "Madre")

    private suspend fun HttpClient.alta(a: AlumnoAltaEscritorioDto): HttpResponse = post("/api/escritorio/alumnos") {
        bearerAuth(token); contentType(ContentType.Application.Json); setBody(a)
    }

    @Test
    fun laSolicitudDeLaAppPideCurpYEdad() {
        val hoyMx = LocalDate.now(ZoneId.of("America/Mexico_City"))
        val base = com.example.eyesofterapp.model.SolicitudAlumnoEntradaDto(1, "Lucía", "Ruiz Pérez", "2017-08-23", "Primaria", 3, "A", edad = edad("2017-08-23"))
        val limpiar = com.example.eyesofterapp.repos.SolicitudAlumnoRepository.Companion::limpiar
        val validar = com.example.eyesofterapp.repos.SolicitudAlumnoRepository.Companion::validar
        assertEquals(Curp.MENSAJE_OBLIGATORIA, validar(limpiar(base), hoyMx))               // sin CURP ya no se acepta
        assertNull(validar(limpiar(base.copy(curp = " rupl170823mhgzrca4 ")), hoyMx))
        assertTrue(validar(limpiar(base.copy(curp = "RUPL170823MHGZRCA4", edad = null)), hoyMx)!!.contains("edad"))
        assertTrue(validar(limpiar(base.copy(curp = "RUPL170823MHGZRCA4", edad = edad("2017-08-23") + 1)), hoyMx)!!.contains("no coincide"))
        assertEquals(Curp.MENSAJE_FORMATO, validar(limpiar(base.copy(curp = "XYZ")), hoyMx))
        assertTrue(validar(limpiar(base.copy(curp = "RUPL170824MHGZRCA4")), hoyMx)!!.contains("no coincide"))
    }

    @Test
    fun laCurpTraeLaFechaYElSiglo() {
        assertEquals(LocalDate.of(2017, 8, 23), Curp.fechaNacimiento("rupl170823mhgzrca4"))
        assertEquals(LocalDate.of(1985, 3, 10), Curp.fechaNacimiento("GOLA850310MHGMPN02"))
        assertFalse(Curp.esValida("GOLA151310MHGMPNA2"))   // mes 13
        assertFalse(Curp.esValida("GOLA150310MZZMPNA2"))   // entidad inexistente
    }

    @Test
    fun sinTutorSeRegistraYDespuesSeLeAsigna() = testApplication {
        val client = servidor(servicios)
        // Solo CURP, nombre, nivel, grado y grupo: la fecha sale de la CURP y la matrícula se genera.
        val r1 = client.alta(lucia)
        assertEquals(HttpStatusCode.Created, r1.status, r1.bodyAsText())
        val creado = r1.body<AlumnoAltaRespuestaDto>()
        assertTrue(creado.creado)
        assertFalse(creado.tutorAsignado)
        assertTrue(creado.alumno.matricula.matches(Regex("^RUPL1708\\d{4}$")), creado.alumno.matricula)
        assertEquals("2017-08-23", creado.alumno.fechaNacimiento)
        assertEquals("A", creado.alumno.grupo)
        assertNull(creado.alumno.tutorNombre)
        assertEquals(0, BasePrueba.cuenta("select count(*) from alumnos where curp = 'RUPL170823MHGZRCA4' and tutor_id is not null"))

        // El tamizaje llega solo con la CURP (el escritorio aún no guardó la matrícula) y no falla sin tutor.
        val t = client.post("/api/escritorio/tamizajes") {
            bearerAuth(token); contentType(ContentType.Application.Json)
            setBody(TamizajeEntradaDto(folio = "ESC-CURP-1", fecha = hoy, semaforo = "ROJO", agudezaOjoDerecho = "20/80", curp = "RUPL170823MHGZRCA4"))
        }
        assertEquals(HttpStatusCode.Created, t.status, t.bodyAsText())
        assertEquals(0, t.body<TamizajeRecibidoDto>().tutoresAvisados)

        // Otro envío, ahora con tutor: ya existe, solo se le asigna el tutor.
        val r2 = client.alta(lucia.copy(tutor = laura))
        assertEquals(HttpStatusCode.OK, r2.status)
        val actualizado = r2.body<AlumnoAltaRespuestaDto>()
        assertFalse(actualizado.creado)
        assertTrue(actualizado.tutorAsignado)
        assertEquals("Laura Ruiz Pérez", actualizado.alumno.tutorNombre)
        assertEquals("7711234567", actualizado.alumno.tutorTelefono)
        assertEquals(creado.alumno.matricula, actualizado.alumno.matricula)

        // Un tercer envío con OTRO tutor no pisa al que ya tiene.
        val r3 = client.alta(lucia.copy(tutor = TutorAltaEscritorioDto("Pedro", "Otro", "7710000000")))
        assertFalse(r3.body<AlumnoAltaRespuestaDto>().tutorAsignado)
        assertEquals(1, BasePrueba.cuenta("select count(*) from alumnos where curp = 'RUPL170823MHGZRCA4'"))
        assertEquals(1, BasePrueba.cuenta("select count(*) from tutores where nombre = 'Laura'"))

        // Se puede buscar por CURP.
        val encontrados = client.get("/api/escritorio/alumnos?q=RUPL1708") { bearerAuth(token) }.body<List<AlumnoEscritorioDto>>()
        assertEquals("RUPL170823MHGZRCA4", encontrados.single().curp)
    }

    @Test
    fun unAlumnoDelPortalSinCurpSeReconocePorMatricula() = testApplication {
        val client = servidor(servicios)
        // Ana (A001) se capturó en el portal antes de pedir CURP.
        val r = client.alta(AlumnoAltaEscritorioDto("LOAA170301MHGPXNA1", "Ana", "López", null, edad("2017-03-01"), "Primaria", 3, "B", matricula = "a001", tutor = laura))
        assertEquals(HttpStatusCode.OK, r.status, r.bodyAsText())
        val dto = r.body<AlumnoAltaRespuestaDto>()
        assertFalse(dto.creado)
        assertFalse(dto.tutorAsignado)   // ya tenía tutor: no se cambia
        assertEquals("María López", dto.alumno.tutorNombre)
        assertEquals("LOAA170301MHGPXNA1", BasePrueba.consulta("select curp from alumnos where id = 1") { it.getString(1) })
    }

    @Test
    fun laCurpDeOtraEscuelaNoSeTocaNiSeMuestra() = testApplication {
        val client = servidor(servicios)
        BasePrueba.ejecutar("update alumnos set curp = 'VABR120211HHGRRNA5' where id = 4")
        val r = client.alta(AlumnoAltaEscritorioDto("VABR120211HHGRRNA5", "Bruno", "Vargas", null, edad("2012-02-11"), "Secundaria", 2, "B", tutor = laura))
        assertEquals(HttpStatusCode.Conflict, r.status)
        assertTrue(r.bodyAsText().contains("CURP_EN_OTRA_ESCUELA"))
        assertEquals(3, BasePrueba.cuenta("select tutor_id from alumnos where id = 4"))
    }

    @Test
    fun mismasReglasQueElPortal() = testApplication {
        val client = servidor(servicios)
        assertEquals(HttpStatusCode.BadRequest, client.alta(lucia.copy(curp = "NO-ES-CURP")).status)
        assertEquals(HttpStatusCode.BadRequest, client.alta(lucia.copy(fechaNacimiento = "2017-08-24")).status)   // no coincide con la CURP
        assertEquals(HttpStatusCode.BadRequest, client.alta(lucia.copy(edad = null)).status)   // la edad es obligatoria
        assertEquals(HttpStatusCode.BadRequest, client.alta(lucia.copy(edad = lucia.edad!! + 1)).status)   // y debe coincidir con la CURP
        assertEquals(HttpStatusCode.BadRequest, client.alta(lucia.copy(nivel = "Secundaria", grado = 4)).status)
        assertEquals(HttpStatusCode.BadRequest, client.alta(lucia.copy(grupo = "Z")).status)
        assertEquals(HttpStatusCode.BadRequest, client.alta(lucia.copy(tutor = laura.copy(telefono = "123"))).status)
        assertEquals(HttpStatusCode.BadRequest, client.alta(lucia.copy(matricula = "A002")).status)   // es de Luis (otra fecha) y además tiene formato viejo
        BasePrueba.ejecutar("update alumnos set matricula = 'LUIS2016' where id = 2")
        assertEquals(HttpStatusCode.Conflict, client.alta(lucia.copy(matricula = "luis2016")).status)   // ya es de Luis
        assertEquals(0, BasePrueba.cuenta("select count(*) from alumnos where curp = 'RUPL170823MHGZRCA4'"))
    }
}
