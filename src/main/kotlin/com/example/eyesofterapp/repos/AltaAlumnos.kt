package com.example.eyesofterapp.repos

import com.example.eyesofterapp.db.BaseDeDatos
import com.example.eyesofterapp.db.ejecutar
import com.example.eyesofterapp.db.entero
import com.example.eyesofterapp.db.uno
import java.security.SecureRandom
import java.sql.Connection
import java.time.LocalDate

/**
 * CURP (Clave Única de Registro de Población): la identidad del alumno en las tres plataformas.
 * Mismas reglas que el portal (Validation/Curp.cs) y el escritorio (registro/Curp.java).
 */
object Curp {
    private val FORMATO = Regex(
        "^[A-Z][AEIOUX][A-Z]{2}\\d{2}(0[1-9]|1[0-2])(0[1-9]|[12]\\d|3[01])[HMX]" +
            "(AS|BC|BS|CC|CL|CM|CS|CH|DF|DG|GT|GR|HG|JC|MC|MN|MS|NT|NL|OC|PL|QT|QR|SP|SL|SR|TC|TS|TL|VZ|YN|ZS|NE)" +
            "[B-DF-HJ-NP-TV-Z]{3}[A-Z\\d]\\d$"
    )
    const val MENSAJE_FORMATO = "La CURP debe tener 18 caracteres, por ejemplo GOLA150310MHGRPNA4."

    fun normalizar(curp: String?): String = curp.orEmpty().trim().uppercase()
    fun esValida(curp: String?): Boolean = FORMATO.matches(normalizar(curp))

    /** Fecha que trae la CURP; el carácter 17 dice el siglo (dígito = 1900, letra = 2000). */
    fun fechaNacimiento(curp: String?): LocalDate? {
        val c = normalizar(curp)
        if (!esValida(c)) return null
        val siglo = if (c[16].isDigit()) 1900 else 2000
        return runCatching { LocalDate.of(siglo + c.substring(4, 6).toInt(), c.substring(6, 8).toInt(), c.substring(8, 10).toInt()) }.getOrNull()
    }

    const val MENSAJE_OBLIGATORIA = "La CURP del alumno es obligatoria."

    /**
     * La edad se pide siempre junto con la CURP (portal, app y escritorio) y debe coincidir con
     * los años cumplidos a [hoy] según la fecha de nacimiento. Devuelve el problema o null.
     */
    fun problemaEdad(edad: Int?, nacimiento: LocalDate, hoy: LocalDate): String? {
        val real = java.time.Period.between(nacimiento, hoy).years
        return when {
            edad == null -> "Escribe la edad del alumno (en años)."
            edad != real -> "La edad no coincide con la fecha de nacimiento de la CURP: debe ser $real años."
            else -> null
        }
    }
}

/** Alumno que manda el escritorio para registrarlo en el portal (POST /api/escritorio/alumnos). */
data class AlumnoEntrante(
    val curp: String, val nombre: String, val apellidos: String, val fechaNacimiento: LocalDate,
    val nivel: String, val grado: Int, val grupo: String, val usaLentes: Boolean,
    val matricula: String?, val plantelId: Int?, val tutor: TutorEntrante?,
)

data class TutorEntrante(val nombre: String, val apellidos: String, val telefono: String, val correo: String?, val parentesco: String)

sealed interface ResultadoAlta {
    /** [creado] = es nuevo en el portal; [tutorAsignado] = se le asignó el tutor que mandó el escritorio. */
    data class Listo(val alumnoId: Int, val creado: Boolean, val tutorAsignado: Boolean) : ResultadoAlta
    /** La CURP ya es de un alumno de una escuela que este equipo no puede ver. */
    data object DeOtraEscuela : ResultadoAlta
    /** El equipo puede ver varias escuelas y no dijo en cuál registrarlo. */
    data object EscuelaAmbigua : ResultadoAlta
    /** La matrícula que mandó ya es de OTRO alumno en esa escuela. */
    data object MatriculaOcupada : ResultadoAlta
    /** Para un alumno NUEVO la matrícula debe cumplir la regla del portal (las anteriores pueden no cumplirla). */
    data object MatriculaInvalida : ResultadoAlta
}

/**
 * Alta de alumnos desde el escritorio. Nunca pisa lo que la escuela capturó en el portal: si el
 * alumno ya existe (por CURP, o por matrícula sin CURP) solo le completa la CURP y, si aún no
 * tiene tutor, le asigna el que se capturó en el escritorio.
 */
class AltaAlumnoRepository(private val db: BaseDeDatos) {

    suspend fun registrar(e: AlumnoEntrante, alcance: IntArray?, usuario: String): ResultadoAlta = db.transaccion { c ->
        // Dos equipos registrando a la misma persona al mismo tiempo: el segundo ve al primero.
        c.uno("select pg_advisory_xact_lock(hashtext(?))", "curp:" + e.curp) { }
        fun visible(plantel: Int) = alcance == null || plantel in alcance

        data class Fila(val id: Int, val plantelId: Int, val tutorId: Int?)
        val porCurp = c.uno("select id, plantel_id, tutor_id from alumnos where curp = ?", e.curp) {
            Fila(it.getInt(1), it.getInt(2), it.entero("tutor_id"))
        }
        if (porCurp != null && !visible(porCurp.plantelId)) return@transaccion ResultadoAlta.DeOtraEscuela

        val matricula = e.matricula?.trim()?.uppercase()?.ifBlank { null }
        val existente = porCurp ?: matricula?.let { m ->
            // Alumno capturado en el portal antes de pedir CURP: se reconoce por su matrícula Y su fecha
            // de nacimiento (la de la CURP), para no ponerle a un alumno la CURP de otro.
            c.uno(
                """select id, plantel_id, tutor_id from alumnos where upper(matricula) = ? and curp is null and fecha_nacimiento = ?
                   and (?::int[] is null or plantel_id = any(?::int[])) and (?::int is null or plantel_id = ?) limit 1""",
                m, e.fechaNacimiento, alcance, alcance, e.plantelId, e.plantelId
            ) { Fila(it.getInt(1), it.getInt(2), it.entero("tutor_id")) }
        }
        if (existente != null) {
            if (porCurp == null) c.ejecutar("update alumnos set curp = ? where id = ?", e.curp, existente.id)
            val asignado = existente.tutorId == null && e.tutor != null
            if (asignado) {
                val tutorId = tutor(c, e.tutor!!, existente.plantelId)
                c.ejecutar("update alumnos set tutor_id = ? where id = ? and tutor_id is null", tutorId, existente.id)
            }
            Auditoria.registrarEn(c, usuario, "ALUMNO_ESCRITORIO_ACTUALIZADO", "Alumno", existente.id,
                "${e.nombre} ${e.apellidos}" + (if (asignado) " · tutor asignado" else ""), null, origen = "escritorio", plantelId = existente.plantelId)
            return@transaccion ResultadoAlta.Listo(existente.id, creado = false, tutorAsignado = asignado)
        }

        val plantel = when {
            e.plantelId != null && visible(e.plantelId) -> e.plantelId
            e.plantelId == null && alcance != null && alcance.size == 1 -> alcance[0]
            else -> return@transaccion ResultadoAlta.EscuelaAmbigua
        }
        val mat = if (matricula != null) {
            if (!Regex("^[A-Z0-9]{6,12}$").matches(matricula)) return@transaccion ResultadoAlta.MatriculaInvalida
            if (c.uno("select 1 from alumnos where plantel_id = ? and upper(matricula) = ?", plantel, matricula) { true } == true)
                return@transaccion ResultadoAlta.MatriculaOcupada
            matricula
        } else generarMatricula(c, plantel, e.curp)

        val tutorId = e.tutor?.let { tutor(c, it, plantel) }
        // Si la escuela ya tiene el grupo en el portal, queda inscrito (y pasa de año con él).
        val grupoId = c.uno(
            "select id from grupos where plantel_id = ? and nivel = ? and grado = ? and letra = ? and activo order by id desc limit 1",
            plantel, e.nivel, e.grado, e.grupo
        ) { it.getInt(1) }
        val id = c.uno(
            """insert into alumnos (matricula, curp, nombre, apellidos, fecha_nacimiento, nivel, grado, grupo, usa_lentes, tutor_id, plantel_id, grupo_escolar_id)
               values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) returning id""",
            mat, e.curp, e.nombre, e.apellidos, e.fechaNacimiento, e.nivel, e.grado, e.grupo, e.usaLentes, tutorId, plantel, grupoId
        ) { it.getInt(1) }!!
        Auditoria.registrarEn(c, usuario, "ALUMNO_ESCRITORIO_CREADO", "Alumno", id,
            "${e.nombre} ${e.apellidos} ($mat)" + (if (tutorId == null) " · sin tutor" else ""), null, origen = "escritorio", plantelId = plantel)
        ResultadoAlta.Listo(id, creado = true, tutorAsignado = tutorId != null)
    }

    /** Hermanos: si en la escuela ya hay un tutor con ese teléfono y nombre, se reutiliza. */
    private fun tutor(c: Connection, t: TutorEntrante, plantel: Int): Int =
        c.uno(
            "select id from tutores where plantel_id = ? and telefono = ? and upper(nombre) = upper(?) and upper(apellidos) = upper(?) order by id limit 1",
            plantel, t.telefono, t.nombre, t.apellidos
        ) { it.getInt(1) }
            ?: c.uno(
                "insert into tutores (nombre, apellidos, telefono, correo, parentesco, plantel_id) values (?, ?, ?, ?, ?, ?) returning id",
                t.nombre, t.apellidos, t.telefono, t.correo, t.parentesco, plantel
            ) { it.getInt(1) }!!

    /** Id del alumno con esa CURP en las escuelas del equipo (para tamizajes que llegan sin matrícula). */
    suspend fun matriculaPorCurp(curp: String, alcance: IntArray?): String? = db.leer { c ->
        c.uno("select matricula from alumnos where curp = ? and (?::int[] is null or plantel_id = any(?::int[]))", curp, alcance, alcance) { it.getString(1) }
    }

    companion object {
        private val azar = SecureRandom()

        /**
         * Misma regla que Servicios/Matriculas.cs del portal: 4 letras de la CURP + año y mes de
         * nacimiento + 4 números, única en la escuela (12 caracteres, cabe en la regla de matrícula).
         */
        fun generarMatricula(c: Connection, plantel: Int, curp: String): String {
            val prefijo = curp.substring(0, 8)
            repeat(50) {
                val m = prefijo + azar.nextInt(10000).toString().padStart(4, '0')
                if (c.uno("select 1 from alumnos where plantel_id = ? and matricula = ?", plantel, m) { true } != true) return m
            }
            error("No se pudo generar una matrícula libre.")
        }
    }
}
