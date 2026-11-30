package com.controlparental.receiver

import android.app.admin.DeviceAdminReceiver
import android.content.Context
import android.content.Intent
import android.widget.Toast

/**
 * Administrador del dispositivo (Device Admin).
 *
 * Su unico objetivo es que Android no deje desinstalar ni "forzar la detencion"
 * de la app sin desactivar antes este administrador, y para desactivarlo hay que
 * pasar por Ajustes > Seguridad > Administradores, que la app protege con PIN.
 *
 * No usa ninguna politica invasiva: solo "force-lock" (bloquear pantalla), que
 * no se invoca nunca. No borra datos, no cambia contraseñas.
 */
class ParentalDeviceAdminReceiver : DeviceAdminReceiver() {

    override fun onEnabled(context: Context, intent: Intent) {
        Toast.makeText(context, "Protección activada: la app ya no se puede desinstalar sin tu PIN", Toast.LENGTH_LONG).show()
    }

    override fun onDisableRequested(context: Context, intent: Intent): CharSequence {
        return "Si desactivas la protección, se podrá desinstalar Control Parental y se dejará de supervisar este teléfono. Pide el PIN a tu padre o madre."
    }

    override fun onDisabled(context: Context, intent: Intent) {
        Toast.makeText(context, "Protección desactivada", Toast.LENGTH_LONG).show()
    }
}
