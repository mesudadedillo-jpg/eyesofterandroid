package com.example.eyesofterapp

import com.example.eyesofterapp.model.LoginGoogleDto
import com.example.eyesofterapp.model.LoginResponseDto
import com.example.eyesofterapp.seguridad.IdentidadGoogle
import com.example.eyesofterapp.seguridad.VerificadorGoogle
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * POST /api/login/google. No se llama a Google: el verificador falso "acepta" los tokens
 * de la tabla de abajo y rechaza cualquier otro (como haría Google con un token falso).
 */
class GoogleTest {
    private val tokens = mapOf(
        "tok-tutor" to IdentidadGoogle("sub-tutor", "tutor@eyesofter.mx", true),
        "tok-tutor-otro-sub" to IdentidadGoogle("sub-otro", "tutor@eyesofter.mx", true),
        "tok-sin-verificar" to IdentidadGoogle("sub-x", "tutor2@eyesofter.mx", false),
        "tok-desconocido" to IdentidadGoogle("sub-y", "nadie@gmail.com", true),
        "tok-inactivo" to IdentidadGoogle("sub-z", "inactivo@eyesofter.mx", true),
    )
    private val falso = VerificadorGoogle { tokens[it] }

    private suspend fun HttpClient.google(token: String): HttpResponse = post("/api/login/google") {
        contentType(ContentType.Application.Json)
        setBody(LoginGoogleDto(token))
    }

    @Test
    fun primeraVezVinculaPorCorreoYDespuesPorSub() = testApplication {
        val envio = EnvioFalso()
        val s = serviciosPrueba(envio = envio, verificadorGoogle = falso)
        val cliente = servidor(s)

        val r = cliente.google("tok-tutor")
        assertEquals(HttpStatusCode.OK, r.status, r.bodyAsText())
        assertEquals("tutor@eyesofter.mx", r.body<LoginResponseDto>().user.username)
        // Quedó en la MISMA tabla que usa el portal, con el proveedor "Google".
        assertEquals(1, BasePrueba.cuenta("select count(*) from asp_net_user_logins where login_provider = 'Google' and provider_key = 'sub-tutor' and user_id = ?", BasePrueba.idDe("tutor@eyesofter.mx")))
        assertTrue(envio.envios.any { it.canal == "aviso" && it.destino == "tutor@eyesofter.mx" })

        // Segunda vez: entra sin volver a vincular ni avisar.
        val avisos = envio.envios.size
        assertEquals(HttpStatusCode.OK, cliente.google("tok-tutor").status)
        assertEquals(avisos, envio.envios.size)
    }

    @Test
    fun unaSolaCuentaDeGooglePorCuenta() = testApplication {
        val cliente = servidor(serviciosPrueba(verificadorGoogle = falso))
        assertEquals(HttpStatusCode.OK, cliente.google("tok-tutor").status)
        val r = cliente.google("tok-tutor-otro-sub")
        assertEquals(HttpStatusCode.Forbidden, r.status)
        assertTrue(r.bodyAsText().contains("GOOGLE_OTRA_CUENTA_GOOGLE"))
    }

    @Test
    fun rechazaTokenFalsoCorreoSinVerificarSinCuentaEInactiva() = testApplication {
        val cliente = servidor(serviciosPrueba(verificadorGoogle = falso))
        assertEquals(HttpStatusCode.Unauthorized, cliente.google("inventado").status)
        listOf(
            "tok-sin-verificar" to "GOOGLE_CORREO_NO_VERIFICADO",
            "tok-desconocido" to "GOOGLE_SIN_CUENTA",
            "tok-inactivo" to "GOOGLE_CUENTA_DESACTIVADA",
        ).forEach { (token, clave) ->
            val r = cliente.google(token)
            assertEquals(HttpStatusCode.Forbidden, r.status, token)
            assertTrue(r.bodyAsText().contains(clave), r.bodyAsText())
        }
        assertEquals(0, BasePrueba.cuenta("select count(*) from asp_net_user_logins"))
    }

    @Test
    fun sinConfiguracionResponde503() = testApplication {
        val r = servidor(serviciosPrueba()).google("tok-tutor")
        assertEquals(HttpStatusCode.ServiceUnavailable, r.status)
    }

    @Test
    fun cuentaBloqueadaNoEntraNiConGoogle() = testApplication {
        val reloj = RelojFalso()
        val cliente = servidor(serviciosPrueba(reloj = reloj, verificadorGoogle = falso))
        repeat(3) { cliente.login("tutor@eyesofter.mx", "mala") }
        assertEquals(HttpStatusCode.TooManyRequests, cliente.google("tok-tutor").status)
    }
}
