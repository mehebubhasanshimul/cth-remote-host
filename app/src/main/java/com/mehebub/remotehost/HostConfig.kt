package com.mehebub.remotehost

import android.content.Context

/**
 * Preset pairing credentials, hidden from the UI.
 *
 * The owner can override them from the hidden settings sheet
 * (long-press the logo/title); overrides persist in prefs and win
 * over these defaults. The defaults are never displayed on screen.
 *
 * NOTE: these defaults live in source code, so anyone who can read
 * the public repository could try them. The owner should change the
 * PIN (and ideally the code) from hidden settings after installing.
 */
object HostConfig {
    const val DEFAULT_CODE = "731946"
    const val DEFAULT_PIN = "5824"

    fun code(context: Context): String {
        val saved = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
            .getString("code", "").orEmpty()
        return if (saved.length in 6..9 && saved.all { it.isDigit() }) saved else DEFAULT_CODE
    }

    fun deviceName(context: Context): String =
        context.getSharedPreferences("settings", Context.MODE_PRIVATE)
            .getString("device_name", "").orEmpty()

    fun pin(context: Context): String {
        val saved = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
            .getString("password", "").orEmpty()
        return if (saved.length == 4 && saved.all { it.isDigit() }) saved else DEFAULT_PIN
    }
}
