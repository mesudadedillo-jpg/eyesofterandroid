package com.example.eyesofterapp

import com.example.eyesofterapp.model.CodigoEnviadoDto
import com.example.eyesofterapp.model.CorreoDto
import com.example.eyesofterapp.model.LoginResponseDto
import com.example.eyesofterapp.model.PlantelDto
import com.example.eyesofterapp.model.RegistroTutorDto
import com.example.eyesofterapp.model.SolicitudAlumnoDto
import com.example.eyesofterapp.model.SolicitudAlumnoEntradaDto
import com.example.eyesofterapp.model.VerificarCorreoDto
import com.example.eyesofterapp.seguridad.CifradoDatos
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Registro de tutores desde la app, confirmación del correo con código y solicitudes de alta
 * de alumnos. Contrato: eyesofterweb/docs/REGISTRO_TUTORES.md.
 */
class RegistroTest {
    private val reloj = RelojFalso()
    private val envio = EnvioFalso()
    private val servicios = serviciosPrueba(reloj, envio = envio)

    private val rosa = RegistroTutorDto(
        nombre = "Rosa", apellidos = "Pérez Gómez", telefono = "775 123 4567", parentesco = "Madre",
        correo = "rosa@ejemplo.mx", password = "Eyesofter1", plantelId = 1, aceptaAviso = true,
    )

    private suspend fun HttpClient.registrar(d: RegistroTutorDto = rosa): HttpResponse =
        post("/api/registro") { contentType(ContentType.Application.Json); setBody(d) }

    private suspend fun HttpClient.verificar(codigo: String, correo: String = rosa.correo): HttpResponse =
        post("/api/registro/verificar") { contentType(ContentType.Application.Json); setBody(VerificarCorreoDto(correo, codigo)) }

    private suspend fun HttpClient.reenviar(correo: String = rosa.correo): HttpResponse =
        post("/api/registro/reenviar") { contentType(ContentType.Application.Json); setBody(CorreoDto(correo)) }

    private fun pasarSegundos(s: Long) { reloj.ahora = reloj.ahora.plusSeconds(s) }

    private fun idRosa() = BasePrueba.consulta("select id from asp_net_users where normalized_email = 'ROSA@EJEMPLO.MX'") { it.getString(1) }!!

    // ---------------------------------------------------------------- registro

    @Test
    fun soloSeMuestranLasEscuelasActivas() = testApplication {
        val client = servidor(servicios)
        BasePrueba.ejecutar("update planteles set activo = false where id = 2")
        assertEquals(listOf(PlantelDto(1, "Primaria Benito Juárez")), client.get("/api/registro/planteles").body<List<PlantelDto>>())
    }

    @Test
    fun registroCreaUnaCuentaDeTutorQueNoEntraHastaConfirmarElCorreo() = testApplication {
        val client = servidor(servicios)
        val r = client.registrar()
        assertEquals(HttpStatusCode.Created, r.status)
        assertEquals(CodigoEnviadoDto("Te enviamos un código de 6 dígitos a rosa@ejemplo.mx.", 60), r.body<CodigoEnviadoDto>())

        val id = idRosa()
        // Rol Tutor (y solo ese), tutor en la escuela elegida, celular solo con dígitos.
        assertEquals(listOf("Tutor"), BasePrueba.consulta(
            "select array_agg(r.name) from asp_net_user_roles ur join asp_net_roles r on r.id = ur.role_id where ur.user_id = ?", id
        ) { (it.getArray(1).array as Array<*>).map { x -> x.toString() } })
        assertEquals("7751234567|1|Madre", BasePrueba.consulta(
            "select t.telefono || '|' || t.plantel_id || '|' || t.parentesco from tutores t join asp_net_users u on u.tutor_id = t.id where u.id = ?", id
        ) { it.getString(1) })
        assertEquals(1, BasePrueba.cuenta("select count(*) from asp_net_users where id = ? and correo_por_verificar and not email_confirmed", id))
        // Constancia del aviso de privacidad aceptado y bitácora.
        assertEquals(1, BasePrueba.cuenta("select count(*) from consentimientos where usuario_id = ? and medio = 'app' and version_aviso = ?", id, VERSION_AVISO))
        assertEquals(1, BasePrueba.cuenta("select count(*) from auditoria where accion = 'REGISTRO_TUTOR' and plantel_id = 1"))

        // El código llegó al correo y en la base solo está su huella (la misma que calcula el portal).
        assertEquals(EnvioFalso.Envio("verificacion", "rosa@ejemplo.mx", envio.ultimoCodigo), envio.envios.single())
        assertEquals(
            CifradoDatos(CifradoDatos.CLAVE_DESARROLLO).firma("verificacion", "$id:${envio.ultimoCodigo}"),
            BasePrueba.consulta("select codigo_hash from codigos_verificacion") { it.getString(1) }
        )

        // Sin confirmar no entra: con la contraseña correcta → 403 CORREO_POR_VERIFICAR.
        val login = client.login(rosa.correo, rosa.password)
        assertEquals(HttpStatusCode.Forbidden, login.status)
        assertEquals("CORREO_POR_VERIFICAR", login.body<ErrorDto>().codigo)
        // Con la contraseña equivocada, el 401 de siempre (no se revela que la cuenta existe).
        assertEquals(HttpStatusCode.Unauthorized, client.login(rosa.correo, "Otra12345").status)

        // Código equivocado: se cuenta el intento.
        val mal = client.verificar(if (envio.ultimoCodigo == "000000") "111111" else "000000")
        assertEquals(HttpStatusCode.BadRequest, mal.status)
        assertEquals(ErrorDto("El código no es correcto. Te quedan 4 intentos.", "CODIGO_INCORRECTO"), mal.body<ErrorDto>())

        assertEquals(HttpStatusCode.OK, client.verificar(envio.ultimoCodigo).status)
        assertEquals(1, BasePrueba.cuenta("select count(*) from asp_net_users where id = ? and not correo_por_verificar and email_confirmed", id))
        assertEquals(1, BasePrueba.cuenta("select count(*) from auditoria where accion = 'CORREO_VERIFICADO' and origen = 'app'"))
        // El mismo código no sirve dos veces.
        assertEquals("CODIGO_VENCIDO", client.verificar(envio.ultimoCodigo).body<ErrorDto>().codigo)

        // Ya confirmado, entra como tutor (CLIENTE en la app) sin que le pida otra vez el aviso.
        val ok = client.login(rosa.correo, rosa.password)
        assertEquals(HttpStatusCode.OK, ok.status)
        val usuario = ok.body<LoginResponseDto>().user
        assertEquals("CLIENTE", usuario.role)
        assertEquals(false, usuario.requiereConsentimiento)
    }

    @Test
    fun unCorreoQueYaTieneCuentaRecibeLaMismaRespuestaYNoSeCreaNada() = testApplication {
        val client = servidor(servicios)
        val cuentas = BasePrueba.cuenta("select count(*) from asp_net_users")
        val normal = client.registrar().body<CodigoEnviadoDto>()
        val existente = client.registrar(rosa.copy(correo = "tutor@eyesofter.mx"))
        assertEquals(HttpStatusCode.Created, existente.status)
        assertEquals(normal.copy(mensaje = normal.mensaje.replace("rosa@ejemplo.mx", "tutor@eyesofter.mx")), existente.body<CodigoEnviadoDto>())
        assertEquals(cuentas + 1, BasePrueba.cuenta("select count(*) from asp_net_users"))
        // Al dueño de la cuenta se le avisa por correo, una vez por hora como máximo.
        client.registrar(rosa.copy(correo = "TUTOR@eyesofter.mx"))
        assertEquals(listOf(EnvioFalso.Envio("aviso", "tutor@eyesofter.mx", "EYESOFTER: ya tienes una cuenta")), envio.envios.filter { it.canal == "aviso" })
        // Ni el registro ni el código le cambian nada a la cuenta que ya existía.
        assertEquals(HttpStatusCode.OK, client.login("tutor@eyesofter.mx").status)
    }

    @Test
    fun losDatosSeValidanIgualQueEnElPortal() = testApplication {
        val client = servidor(servicios)
        listOf(
            rosa.copy(telefono = "775123456"),
            rosa.copy(correo = "rosa@ejemplo"),
            rosa.copy(parentesco = "Vecino"),
            rosa.copy(plantelId = 99),
            rosa.copy(aceptaAviso = false),
            rosa.copy(password = "sinmayus1"),
            rosa.copy(nombre = "R"),
        ).forEach {
            val r = client.registrar(it)
            assertEquals(HttpStatusCode.BadRequest, r.status, "Debió rechazar $it")
            assertEquals("DATOS_INVALIDOS", r.body<ErrorDto>().codigo)
        }
        assertEquals(0, BasePrueba.cuenta("select count(*) from asp_net_users where normalized_email = 'ROSA@EJEMPLO.MX'"))
        assertTrue(envio.envios.isEmpty())
    }

    @Test
    fun reenviarRespetaElLimiteYAnulaElCodigoAnterior() = testApplication {
        val client = servidor(servicios)
        client.registrar()
        val primero = envio.ultimoCodigo
        val respuesta = client.reenviar().body<CodigoEnviadoDto>()
        // Antes de un minuto no se manda otro, pero la respuesta es la misma.
        assertEquals(1, envio.envios.size)
        assertEquals(respuesta, client.reenviar("nadie@ejemplo.mx").body<CodigoEnviadoDto>())
        assertEquals(respuesta, client.reenviar("tutor@eyesofter.mx").body<CodigoEnviadoDto>())
        assertEquals(1, envio.envios.size)

        pasarSegundos(61)
        client.reenviar("ROSA@ejemplo.mx")
        assertEquals(2, envio.envios.size)
        // El primer código ya no sirve (lo que se escribe se compara con el nuevo); el nuevo sí.
        if (primero != envio.ultimoCodigo) assertEquals("CODIGO_INCORRECTO", client.verificar(primero).body<ErrorDto>().codigo)
        assertEquals(HttpStatusCode.OK, client.verificar(envio.ultimoCodigo).status)
        // Una cuenta ya confirmada no recibe más códigos.
        pasarSegundos(61)
        client.reenviar()
        assertEquals(2, envio.envios.size)
    }

    @Test
    fun elCodigoVenceALos15MinutosYAguantaCincoIntentos() = testApplication {
        val client = servidor(servicios)
        client.registrar()
        val bueno = envio.ultimoCodigo
        val malo = if (bueno == "000000") "111111" else "000000"
        repeat(4) { client.verificar(malo) }
        assertEquals("El código no es correcto y ya no sirve. Pide uno nuevo.", client.verificar(malo).body<ErrorDto>().error)
        // Ya con 5 intentos, ni el código correcto sirve.
        assertEquals("CODIGO_VENCIDO", client.verificar(bueno).body<ErrorDto>().codigo)

        pasarSegundos(61)
        client.reenviar()
        pasarSegundos(15 * 60 + 1)
        assertEquals("CODIGO_VENCIDO", client.verificar(envio.ultimoCodigo).body<ErrorDto>().codigo)
    }

    @Test
    fun registrarseOtraVezSinHaberConfirmadoMandaOtroCodigo() = testApplication {
        val client = servidor(servicios)
        client.registrar()
        pasarSegundos(61)
        assertEquals(HttpStatusCode.Created, client.registrar(rosa.copy(password = "OtraClave9")).status)
        assertEquals(listOf("verificacion", "verificacion"), envio.envios.map { it.canal })
        assertEquals(1, BasePrueba.cuenta("select count(*) from asp_net_users where normalized_email = 'ROSA@EJEMPLO.MX'"))
    }

    // ---------------------------------------------------------------- solicitudes de alta

    private val luis = SolicitudAlumnoEntradaDto(
        plantelId = 1, nombre = " Luis ", apellidos = "López", fechaNacimiento = "2017-03-25",
        nivel = "Primaria", grado = 4, grupo = "b", usaLentes = false,
        curp = "LOLU170325HHGPSSA1",
        edad = java.time.Period.between(java.time.LocalDate.of(2017, 3, 25), java.time.LocalDate.now(java.time.ZoneId.of("America/Mexico_City"))).years,
    )

    private suspend fun HttpClient.solicitar(token: String, e: SolicitudAlumnoEntradaDto = luis): HttpResponse =
        post("/api/solicitudes-alumno") { bearerAuth(token); contentType(ContentType.Application.Json); setBody(e) }

    @Test
    fun elTutorSolicitaElAltaYDireccionDeEsaEscuelaRecibeElAviso() = testApplication {
        val client = servidor(servicios)
        val token = client.tokenDe("tutor@eyesofter.mx")
        val alumnos = BasePrueba.cuenta("select count(*) from alumnos")

        val r = client.solicitar(token)
        assertEquals(HttpStatusCode.Created, r.status)
        val s = r.body<SolicitudAlumnoDto>()
        assertEquals(listOf("Luis", "B", "Pendiente", "Primaria Benito Juárez"), listOf(s.nombre, s.grupo, s.estado, s.plantel))
        // NO se crea el alumno: eso lo hace Dirección al aprobar en el portal.
        assertEquals(alumnos, BasePrueba.cuenta("select count(*) from alumnos"))
        // El tutor_id sale de la sesión.
        assertEquals(1, BasePrueba.cuenta("select count(*) from solicitudes_alumno where id = ? and tutor_id = 1", s.id))
        // Aviso solo para Dirección de la escuela 1 (no Enfermería, no otras escuelas).
        assertEquals(listOf(BasePrueba.idDe("direccion@eyesofter.mx")), BasePrueba.consulta(
            "select array_agg(usuario_id) from notificaciones where tipo = 'SOLICITUD_ALUMNO'"
        ) { (it.getArray(1).array as Array<*>).map { x -> x.toString() } })
        assertEquals("solicitudes-alumno", BasePrueba.consulta("select datos->>'ruta' from notificaciones where tipo = 'SOLICITUD_ALUMNO'") { it.getString(1) })

        // Lo ve en "Mis alumnos"; otro tutor no.
        assertEquals(listOf(s), client.get("/api/solicitudes-alumno") { bearerAuth(token) }.body<List<SolicitudAlumnoDto>>())
        assertEquals(emptyList(), client.get("/api/solicitudes-alumno") { bearerAuth(client.tokenDe("tutor2@eyesofter.mx")) }.body<List<SolicitudAlumnoDto>>())
    }

    @Test
    fun laSolicitudSeValidaComoUnAlumnoDelPortal() = testApplication {
        val client = servidor(servicios)
        val token = client.tokenDe("tutor@eyesofter.mx")
        listOf(
            luis.copy(nivel = "Secundaria", fechaNacimiento = "2013-01-01"),   // grado 4 en secundaria
            luis.copy(fechaNacimiento = "2023-01-01"),                          // 3 años
            luis.copy(fechaNacimiento = "2017-02-30"),                          // fecha imposible
            luis.copy(fechaNacimiento = "2030-01-01"),                          // futura
            luis.copy(grupo = "G"),
            luis.copy(plantelId = 99),
            luis.copy(nombre = "L"),
            luis.copy(curp = ""),                                               // la CURP es obligatoria
            luis.copy(edad = null),                                             // la edad también
            luis.copy(edad = 3),                                                // y debe coincidir con la CURP
        ).forEach {
            val r = client.solicitar(token, it)
            assertEquals(HttpStatusCode.BadRequest, r.status, "Debió rechazar $it")
            assertEquals("DATOS_INVALIDOS", r.body<ErrorDto>().codigo)
        }
        assertEquals(0, BasePrueba.cuenta("select count(*) from solicitudes_alumno"))
    }

    @Test
    fun soloTutoresYConMaximoDeDiezPendientes() = testApplication {
        val client = servidor(servicios)
        assertEquals(HttpStatusCode.Forbidden, client.solicitar(client.tokenDe("enfermeria@eyesofter.mx")).status)
        assertEquals(HttpStatusCode.Unauthorized, client.post("/api/solicitudes-alumno").status)

        val token = client.tokenDe("tutor@eyesofter.mx")
        repeat(10) { assertEquals(HttpStatusCode.Created, client.solicitar(token).status) }
        val r = client.solicitar(token)
        assertEquals(HttpStatusCode.TooManyRequests, r.status)
        assertEquals("DEMASIADAS_SOLICITUDES", r.body<ErrorDto>().codigo)
        // Si Dirección revisa una, puede mandar otra.
        BasePrueba.ejecutar("update solicitudes_alumno set estado = 'Rechazada' where id = 1")
        assertEquals(HttpStatusCode.Created, client.solicitar(token).status)
    }
}
