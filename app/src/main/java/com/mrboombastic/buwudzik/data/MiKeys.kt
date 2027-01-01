package com.mrboombastic.buwudzik.data

import android.content.Context
import androidx.core.content.edit
import com.mrboombastic.buwudzik.device.MiCrypto
import com.mrboombastic.buwudzik.device.PvvxDeviceController

/**
 * The keys a clock on the original firmware gave this phone when the modified firmware was installed
 * over it ("mi_keys": `<mac>_token`, `<mac>_bind`, in hex). They belong to the clock, so they are kept.
 */
class MiKeyStore(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun store(mac: String, keys: PvvxDeviceController.MiKeys) = prefs.edit {
        putString(mac + TOKEN, MiCrypto.hex(keys.token))
        putString(mac + BIND, MiCrypto.hex(keys.bindKey))
    }

    /** Hex, or null when this phone never installed over the clock's original firmware. */
    fun token(mac: String): String? = prefs.getString(mac + TOKEN, null)
    fun bindKey(mac: String): String? = prefs.getString(mac + BIND, null)

    /** Removes the clock's keys (when the clock is removed from the app). */
    fun forget(mac: String) = prefs.edit { remove(mac + TOKEN); remove(mac + BIND) }

    companion object {
        const val PREFS = "mi_keys"
        private const val TOKEN = "_token"
        private const val BIND = "_bind"

        /**
         * A freshly installed original firmware has no login key for this phone: forget the old one,
         * so the first connect pairs at once instead of being dropped by the clock.
         */
        fun forgetOriginalLogin(context: Context, mac: String) = TokenStorage(context).removeToken(mac)
    }
}
