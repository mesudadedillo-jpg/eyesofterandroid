package com.example.eyesofterapp.model

import kotlinx.serialization.Serializable

// ---------------------------------------------------------------------------
// CONTRATO CON LA APP (copia del lado del servidor)
//
// Estas clases describen el JSON que viaja entre la app y el servidor.
// La app tiene su propia copia en
//   app/shared/src/commonMain/kotlin/com/example/eyesofterapp/data/model/AuthDtos.kt
// Si cambias un nombre de campo aquí, cámbialo también allá y en docs/API.md;
// si no, la app ya no podrá leer la respuesta.
//
// Diferencias con la copia de la app:
//  - El paquete es ...model en vez de ...data.model (el JSON no usa el paquete,
//    así que no afecta).
//  - No tiene la función toDomain(), porque usa clases que solo existen en la app.
// ---------------------------------------------------------------------------

/**
 * Lo que la app envía en POST /api/login. "username" acepta el CORREO de la cuenta
 * (las cuentas las crea Dirección en el portal) o el nombre de usuario de Identity.
 */
@Serializable
data class LoginRequestDto(
    val username: String,
    val password: String,
    /** Código de 6 dígitos de la app autenticadora, si la cuenta tiene verificación en dos pasos. */
    val codigo: String? = null,
)

/** POST /api/login/google: el "ID token" que Google le dio a la app o al escritorio. */
@Serializable
data class LoginGoogleDto(
    val idToken: String,
    /** Código de 6 dígitos si la cuenta tiene verificación en dos pasos (igual que /api/login). */
    val codigo: String? = null,
)

/** Datos públicos del usuario (nunca incluye la contraseña). */
@Serializable
data class UserDto(
    /** Correo de la cuenta. */
    val username: String,
    val fullName: String,
    /** ADMINISTRADOR (Dirección), SUPERVISOR (Enfermería), CLIENTE (Tutor), DOCTOR (Especialista) o ALUMNO. */
    val role: String,
    /** Id de la cuenta (el mismo del portal). */
    val id: String = "",
    /** true = es tutor y no ha aceptado la versión vigente del aviso de privacidad (C-RC-08). */
    val requiereConsentimiento: Boolean = false,
    /**
     * Hijos que entran con esta cuenta de tutor. Si no está vacío, la app pregunta
     * "¿Quién va a entrar?" (el tutor o uno de ellos) y, para un hijo, pide su sesión con
     * POST /api/login/perfil. Vacío para todos los demás.
     */
    val perfiles: List<PerfilDto> = emptyList(),
    /** true = sesión de un hijo con la cuenta de su tutor (role = ALUMNO). */
    val perfilAlumno: Boolean = false,
)

/** Un hijo que comparte la cuenta del tutor. */
@Serializable
data class PerfilDto(val alumnoId: Int, val nombre: String, val grado: String)

/** POST /api/login/perfil: entrar como ese hijo (o como tutor con alumnoId = null). */
@Serializable
data class PerfilEntradaDto(val alumnoId: Int? = null)

/** Lo que el servidor responde cuando el login es correcto. */
@Serializable
data class LoginResponseDto(
    val token: String,
    val user: UserDto
)

/** GET /api/consentimiento. */
@Serializable
data class ConsentimientoDto(
    val versionVigente: String,
    val aceptado: Boolean,
    val aceptadoEn: String? = null,
    /** Textos completos en el portal (C-RS-07). */
    val urlAviso: String,
    val urlTerminos: String,
)

/** POST /api/consentimiento. */
@Serializable
data class AceptarConsentimientoDto(val version: String, val acepto: Boolean = true)

/** POST /api/reportes: falla o duda desde la app (C-RS-04). */
@Serializable
data class ReporteEntradaDto(
    /** FALLA o DUDA. */
    val tipo: String,
    val mensaje: String,
    val correo: String? = null,
    /** ANDROID o IOS. */
    val plataforma: String = "ANDROID",
)

@Serializable
data class ReporteRecibidoDto(val id: Int)

/** POST /api/recuperar/solicitar: "cuenta" es el correo o el celular de 10 dígitos. */
@Serializable
data class SolicitarCodigoDto(val cuenta: String)

/** Respuesta de /api/recuperar/solicitar: la misma exista o no la cuenta. */
@Serializable
data class CodigoSolicitadoDto(
    val mensaje: String,
    /** "sms" o "correo": dónde buscar el código. */
    val canal: String,
    val minutosVigencia: Int,
)

/** POST /api/recuperar/restablecer. */
@Serializable
data class RestablecerPasswordDto(val cuenta: String, val codigo: String, val password: String)

/** GET /api/hijos/acceso: cómo entra cada hijo del tutor a la app. */
@Serializable
data class AccesoHijoDto(
    val alumnoId: Int,
    val nombre: String,
    val grado: String,
    /** Entra con la cuenta del tutor (al iniciar sesión se elige el perfil). */
    val conCuentaTutor: Boolean,
    /** Usuario de su cuenta propia; null si no tiene. Nunca lleva correo. */
    val usuarioPropio: String? = null,
    /** Usuario sugerido para crearle su cuenta. */
    val sugerencia: String = "",
)

/** PUT /api/hijos/{id}/acceso. */
@Serializable
data class CambiarAccesoHijoDto(val conCuentaTutor: Boolean)

/** POST /api/hijos/{id}/cuenta (usuario + contraseña) y POST /api/hijos/{id}/cuenta/password (solo contraseña). */
@Serializable
data class CuentaHijoDto(val usuario: String = "", val password: String)
