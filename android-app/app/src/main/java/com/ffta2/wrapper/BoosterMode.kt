package com.ffta2.wrapper

import android.app.ActivityManager
import android.app.GameManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings

/**
 * BOOSTER MODE — la parte del "Game Booster" de Samsung que una app normal
 * puede replicar de verdad:
 *
 *  1) MODO PRIORIDAD (DND "solo alarmas"): silencia llamadas y notificaciones
 *     (excepto alarmas) mientras juegas, igual que el "Modo Prioridad" de
 *     Samsung. Requiere el acceso "No molestar" (ACCESS_NOTIFICATION_POLICY),
 *     que Android solo deja conceder a mano en Ajustes (una vez); la app lo
 *     pide con un diálogo la primera vez y desde el panel ⚡ cuando falte.
 *  2) GAME MODE API (Android 12+): LECTURA del modo de juego que el usuario
 *     ha elegido en el sistema (Game Dashboard / Game Booster de Samsung):
 *     el panel ⚡ lo muestra ("Rendimiento"/"Batería"/"Estándar"). OJO: una
 *     app NO puede pedir GAME_MODE_PERFORMANCE — setGameMode es @SystemApi
 *     (solo apps del sistema). Lo que sí controla la app ya lo hace
 *     OptimalMode: setSustainedPerformanceMode + 60 Hz + pantalla encendida.
 *  3) LECTURAS para el panel de estado: temperatura de batería, nivel y
 *     estado de carga, RAM libre, ahorro de batería y modo de juego actual.
 *
 * Lo que NINGUNA app normal puede (ni esta): subir frecuencias de CPU/GPU,
 * forzar la gestión térmica, fijar el modo de juego o matar apps de fondo
 * para "liberar RAM". Eso lo hace el Game Booster de Samsung porque es una
 * app del sistema firmada por el fabricante. (Con "minimizar = cerrar" este
 * wrapper ya devuelve TODA su RAM al sistema al salir, que es lo más
 * parecido legal.)
 *
 * ROBUSTEZ DEL DND: el filtro que había antes se guarda en SharedPreferences
 * ANTES de tocarlo, y se restaura al cerrar la app (onDestroy con
 * isFinishing). Si una sesión muere sin restaurar (kill del sistema), el
 * siguiente arranque lo detecta y lo repara (self-healing) sin pisar el
 * estado que el usuario haya puesto a mano mientras tanto.
 */
object BoosterMode {

    private const val PREFS = "booster"
    private const val KEY_ENABLED = "enabled"          // preferencia del usuario (default: true)
    private const val KEY_APPLIED = "dnd_applied"      // DND puesto por nosotros, pendiente de restaurar
    private const val KEY_PREV = "dnd_prev_filter"     // filtro que había antes de activarlo
    private const val KEY_DIALOG_SHOWN = "dnd_dialog_shown"

    /** Filtro que imita el "Modo Prioridad" de Samsung: todo silenciado excepto alarmas. */
    private val BOOSTER_FILTER = NotificationManager.INTERRUPTION_FILTER_ALARMS

    // Estado en memoria del proceso. Sobrevive a recreate() (renderer
    // muerto): la Activity nueva no debe volver a guardar "prev" (ya está
    // el DND nuestro activo).
    private var appliedThisProcess = false

    // ======================================================================
    // API pública
    // ======================================================================

    /** Preferencia del usuario: booster encendido (por defecto) o apagado con ⚡. */
    fun isEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, true)

    /** ¿El Modo Prioridad está AHORA silenciando llamadas y notificaciones? */
    fun isDndActive(context: Context): Boolean {
        if (appliedThisProcess) return true
        return nm(context)?.currentInterruptionFilter == BOOSTER_FILTER
    }

    /** ¿Ya concedió el acceso "No molestar" en Ajustes? */
    fun isDndGranted(context: Context): Boolean =
        nm(context)?.isNotificationPolicyAccessGranted == true

    /**
     * Arranque / reanudación de la app: aplica lo que toque según la
     * preferencia del usuario y los permisos. Idempotente y barata: se puede
     * llamar en cada onCreate/onResume sin efectos secundarios.
     */
    fun apply(context: Context) {
        if (!isEnabled(context)) return
        applyDnd(context)
    }

    /** Toggle desde el panel ⚡ (power button). */
    fun setActive(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, on).apply()
        if (on) {
            applyDnd(context)
        } else {
            restoreDnd(context)
        }
    }

    /** Cierre real de la app (onDestroy con isFinishing): devolverlo todo a su sitio. */
    fun restoreIfNeeded(context: Context) {
        restoreDnd(context)
    }

    /** Abre Ajustes → "Acceso a No molestar" (el usuario activa el toggle a mano). */
    fun openDndSettings(context: Context) {
        try {
            context.startActivity(
                Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (_: Exception) {
            // Ajustes no disponibles en este dispositivo (raro): no hacer nada.
        }
    }

    /** ¿Hay que mostrar ya el diálogo de primera vez pidiendo el permiso? */
    fun shouldAskForPermission(context: Context): Boolean {
        val p = prefs(context)
        return !p.getBoolean(KEY_DIALOG_SHOWN, false) &&
            !isDndGranted(context) &&
            p.getBoolean(KEY_ENABLED, true)
    }

    /** Marca el diálogo como mostrado (solo se pregunta UNA vez en la vida de la app). */
    fun markPermissionAsked(context: Context) {
        prefs(context).edit().putBoolean(KEY_DIALOG_SHOWN, true).apply()
    }

    // ======================================================================
    // Modo Prioridad (DND)
    // ======================================================================

    private fun applyDnd(context: Context) {
        val nm = nm(context) ?: return
        if (!nm.isNotificationPolicyAccessGranted) return // el panel ⚡ indicará "falta permiso"

        if (appliedThisProcess) return // recreate(): sigue activo, no re-guardar "prev"

        val p = prefs(context)

        if (p.getBoolean(KEY_APPLIED, false)) {
            // Sesión anterior murió sin restaurar (kill del sistema).
            if (nm.currentInterruptionFilter != BOOSTER_FILTER) {
                // El usuario tocó el DND a mano después del crash: su estado
                // actual es el punto de partida válido.
                p.edit().putInt(KEY_PREV, nm.currentInterruptionFilter).apply()
            }
            // Si current == BOOSTER_FILTER, el DND sigue siendo nuestro:
            // el KEY_PREV guardado sigue siendo válido.
        } else {
            p.edit().putInt(KEY_PREV, nm.currentInterruptionFilter).apply()
        }

        // Persistir ANTES de cambiar el filtro: si el proceso muere justo
        // después, el siguiente arranque sabe qué restaurar.
        p.edit().putBoolean(KEY_APPLIED, true).apply()

        val ok = try {
            nm.setInterruptionFilter(BOOSTER_FILTER)
            true
        } catch (_: Exception) {
            // SecurityException si revocaron el acceso a medio juego, etc.
            false
        }
        appliedThisProcess = ok
        if (!ok) {
            // No se pudo poner (política rara del fabricante): deshacer marca.
            p.edit().putBoolean(KEY_APPLIED, false).apply()
        }
    }

    private fun restoreDnd(context: Context) {
        val nm = nm(context) ?: return
        val p = prefs(context)

        if (!p.getBoolean(KEY_APPLIED, false)) {
            appliedThisProcess = false
            return
        }

        val prev = p.getInt(KEY_PREV, NotificationManager.INTERRUPTION_FILTER_ALL)
        p.edit().putBoolean(KEY_APPLIED, false).apply()
        appliedThisProcess = false

        // Si el usuario cambió el DND a mano durante la partida, respetarlo:
        // solo restauramos si sigue puesto NUESTRO filtro.
        if (nm.currentInterruptionFilter != BOOSTER_FILTER) return
        try {
            nm.setInterruptionFilter(prev)
        } catch (_: Exception) {
            // Sin acceso (lo revocaron en Ajustes): nada que restaurar.
        }
    }

    // ======================================================================
    // Game Mode API (Android 12+) — SOLO LECTURA
    //
    // El modo de juego lo elige el USUARIO desde el sistema (Game Dashboard
    // en Pixel / Game Booster en Samsung). setGameMode() es @SystemApi:
    // una app normal no puede pedir "modo rendimiento". Lo único que
    // podemos hacer es leerlo para el panel ⚡ (getGameMode, API 31+).
    // Lo que sí controla la app (rendimiento sostenido, 60 Hz, pantalla
    // encendida) ya lo hace OptimalMode desde siempre.
    // ======================================================================

    /** Modo de juego actual según el sistema (para el panel). null = API < 31 o error. */
    fun gameModeLabel(context: Context): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        return try {
            when ((context.getSystemService(Context.GAME_SERVICE) as? GameManager)?.gameMode) {
                GameManager.GAME_MODE_PERFORMANCE -> "Rendimiento"
                GameManager.GAME_MODE_BATTERY -> "Batería"
                GameManager.GAME_MODE_STANDARD -> "Estándar"
                GameManager.GAME_MODE_UNSUPPORTED -> "No soportado"
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    // ======================================================================
    // Lecturas para el panel de estado (sin permisos extra)
    // ======================================================================

    data class Snapshot(
        /** Preferencia del usuario (botón ⚡). */
        val enabled: Boolean,
        /** El Modo Prioridad está silenciando ahora mismo. */
        val dndActive: Boolean,
        /** Acceso "No molestar" concedido en Ajustes. */
        val dndGranted: Boolean,
        /** Temperatura de batería en °C (-1 = desconocida). */
        val battTempC: Float,
        /** Nivel de batería en % (-1 = desconocido). */
        val battPct: Int,
        /** Batería cargando (o llena en el cargador). */
        val charging: Boolean,
        /** RAM libre en MB. */
        val ramFreeMB: Long,
        /** RAM libre en % del total. */
        val ramFreePct: Int,
        /** Ahorro de batería activo (limita CPU/GPU). */
        val powerSave: Boolean,
        /** Modo de juego del sistema ("Rendimiento", ...) o null. */
        val gameMode: String?
    )

    /**
     * Foto del estado del dispositivo para el panel ⚡. Barata (registra un
     * receiver null contra el sticky broadcast de batería + ActivityManager):
     * pensada para llamarse ~1 vez por segundo con el panel abierto.
     */
    fun snapshot(context: Context): Snapshot {
        val nm = nm(context)

        val batt = try {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        } catch (_: Exception) {
            null
        }
        val temp = batt?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1) ?: -1
        val level = batt?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batt?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val status = batt?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val pct = if (level > 0 && scale > 0) level * 100 / scale else -1

        val mi = ActivityManager.MemoryInfo()
        try {
            (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager)
                .getMemoryInfo(mi)
        } catch (_: Exception) {
        }

        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager

        return Snapshot(
            enabled = isEnabled(context),
            dndActive = appliedThisProcess ||
                nm?.currentInterruptionFilter == BOOSTER_FILTER,
            dndGranted = nm?.isNotificationPolicyAccessGranted == true,
            battTempC = if (temp > 0) temp / 10f else -1f,
            battPct = pct,
            charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL,
            ramFreeMB = mi.availMem / (1024L * 1024L),
            ramFreePct = if (mi.totalMem > 0) {
                (mi.availMem * 100 / mi.totalMem).toInt()
            } else {
                0
            },
            powerSave = pm?.isPowerSaveMode == true,
            gameMode = gameModeLabel(context)
        )
    }

    // ======================================================================

    private fun nm(context: Context): NotificationManager? =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
