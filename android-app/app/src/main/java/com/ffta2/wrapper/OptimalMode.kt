package com.ffta2.wrapper

import android.app.Activity
import android.content.Context
import android.os.PowerManager
import android.view.WindowManager
import android.widget.Toast

/**
 * "Modo óptimo": solo lo que Android permite de verdad y que ayuda a un juego
 * dentro de un WebView. Llamar UNA vez desde MainActivity.onCreate(), después
 * de setupWindow().
 */
object OptimalMode {

    fun apply(activity: Activity) {
        val window = activity.window
        val pm = activity.getSystemService(Context.POWER_SERVICE) as PowerManager

        // 1) Rendimiento sostenido (API 24+, soporte depende del equipo).
        //    Evita que la CPU/GPU suban al máximo y luego se estrangulen por
        //    calor: FPS más estables en sesiones largas.
        if (pm.isSustainedPerformanceModeSupported) {
            window.setSustainedPerformanceMode(true)
        }

        // 2) Pantalla siempre encendida mientras se juega.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        // 3) Pedir 60 Hz. El juego (NDS) va a 60 FPS: en pantallas de 90/120 Hz
        //    el compositor hace trabajo extra sin beneficio. Es una preferencia:
        //    el sistema la respeta si la pantalla soporta 60 Hz.
        window.attributes = window.attributes.apply { preferredRefreshRate = 60f }

        // 4) Ahorro de batería activo = CPU/GPU limitadas por el sistema.
        //    No se puede apagar desde una app; solo avisar.
        if (pm.isPowerSaveMode) {
            Toast.makeText(
                activity,
                "Ahorro de batería activo: desactívalo para jugar con mejor rendimiento",
                Toast.LENGTH_LONG
            ).show()
        }
    }
}
