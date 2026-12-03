package org.bolcr.letmeknow.radio

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.provider.Settings as AndroidSettings
import android.widget.Toast

/**
 * The LetMeKnow icon on the radio: starts the bubbles and the connection to the phone and goes away at once, so the
 * app that was on screen stays. Without permission to float over the apps nothing would show, so then it opens the
 * settings instead.
 */
class Start : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!AndroidSettings.canDrawOverlays(this)) {
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } else {
            RadioService.start(this)
            Toast.makeText(this, if (RadioService.phone != null) "LetMeKnow está conectado" else "LetMeKnow está buscando el teléfono", Toast.LENGTH_SHORT).show()
        }
        finish()
    }
}
