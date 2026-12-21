package org.bolcr.letmeknow.radio

import android.app.Activity
import android.os.Bundle

/**
 * Test (panel button 7): an invisible screen of LetMeKnow comes to the front, which makes the radio give it the
 * sound (the FM stops), says a sentence, goes away and opens the radio's FM app again.
 */
class FrontVoice : Activity() {
    private lateinit var lab: PauseLab

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        lab = PauseLab(this)
        lab.speak(ended = {
            runCatching { lab.openRadio() }
            finish()
        }) { }
    }

    override fun onDestroy() {
        lab.close()
        super.onDestroy()
    }
}
