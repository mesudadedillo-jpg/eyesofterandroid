package com.example.eyesofterapp.model

import kotlinx.serialization.Serializable

// ---------------------------------------------------------------------------
// CONTRATO CON LA APP: registro de tutores y alta de alumnos (copia del servidor).
//
// La app tiene la misma clase en
//   eyesofterweb/EyesofterApp/app/shared/src/commonMain/kotlin/com/example/eyesofterapp/data/model/RegistroDtos.kt
// y las reglas están en eyesofterweb/docs/REGISTRO_TUTORES.md.
// Si cambias un nombre de campo aquí, cámbialo allá: el JSON viaja con estos nombres.
// ---------------------------------------------------------------------------

/** Escuela que el tutor puede elegir al registrarse (GET /api/registro/planteles). */
@Serializable
data class PlantelDto(val id: Int, val nombre: String)

/** POST /api/registro: el tutor crea su cuenta. Siempre queda con el rol Tutor. */
@Serializable
data class RegistroTutorDto(
    val nombre: String = "",
    val apellidos: String = "",
    /** 10 dígitos. */
    val telefono: String = "",
    /** Madre, Padre, Tutor legal, Abuela, Abuelo u Otro. */
    val parentesco: String = "",
    val correo: String = "",
    val password: String = "",
    val plantelId: Int = 0,
    /** Aceptó el aviso de privacidad vigente (C-RC-08). */
    val aceptaAviso: Boolean = false,
    // OJO: aquí NO hay campo "rol". Aunque alguien lo mande en el JSON, se ignora:
    // la cuenta creada desde la app siempre es de Tutor.
)

/**
 * Respuesta de /api/registro y /api/registro/reenviar. Es la MISMA exista o no ya una
 * cuenta con ese correo: así nadie puede averiguar quién está registrado.
 */
@Serializable
data class CodigoEnviadoDto(val mensaje: String, val reenviarEnSegundos: Int = 60)

/** POST /api/registro/reenviar ("Reenviar código"). */
@Serializable
data class CorreoDto(val correo: String = "")

/** POST /api/registro/verificar: el código de 6 dígitos que llegó al correo. */
@Serializable
data class VerificarCorreoDto(val correo: String = "", val codigo: String = "")

@Serializable
data class MensajeDto(val mensaje: String)

/** POST /api/solicitudes-alumno (sesión de tutor): pedir el alta de un alumno. */
@Serializable
data class SolicitudAlumnoEntradaDto(
    val plantelId: Int = 0,
    val nombre: String = "",
    val apellidos: String = "",
    /** "AAAA-MM-DD". */
    val fechaNacimiento: String = "",
    /** "Primaria" o "Secundaria". */
    val nivel: String = "",
    val grado: Int = 0,
    /** Una letra de la A a la F. */
    val grupo: String = "",
    val usaLentes: Boolean = false,
    /** CURP del alumno. Obligatoria, igual que en el portal y el escritorio. */
    val curp: String = "",
    /** Edad en años cumplidos. Obligatoria; debe coincidir con la fecha de nacimiento de la CURP. */
    val edad: Int? = null,
)

/** Una solicitud de alta y en qué va (GET y POST /api/solicitudes-alumno). */
@Serializable
data class SolicitudAlumnoDto(
    val id: Int,
    val nombre: String,
    val apellidos: String,
    /** Nombre de la escuela. */
    val plantel: String,
    val nivel: String,
    val grado: Int,
    val grupo: String,
    /** "Pendiente", "Aprobada" o "Rechazada". */
    val estado: String,
    val motivoRechazo: String? = null,
    /** ISO 8601 en UTC. */
    val creadaEn: String,
)
