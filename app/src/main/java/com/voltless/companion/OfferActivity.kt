package com.voltless.companion

import android.app.Activity
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.voltless.companion.core.Core
import com.voltless.companion.core.humanSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * The Accept / Decline window for an incoming file. Plain framework views on purpose: it can appear while nothing
 * else of the UI is loaded, and Compose would cost far more memory than two buttons are worth. It has no other way
 * out (Back and outside taps do nothing) and closes itself once the offer is answered or withdrawn.
 */
class OfferActivity : Activity() {
    private var watcher: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        setFinishOnTouchOutside(false)
        setTitle("Incoming file")

        val pad = (20 * resources.displayMetrics.density).toInt()
        val message = TextView(this).apply { textSize = 17f }
        val accept = Button(this).apply { text = "Accept"; setOnClickListener { Core.engine.respondToOffer(true) } }
        val decline = Button(this).apply { text = "Decline"; setOnClickListener { Core.engine.respondToOffer(false) } }
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, pad, 0, 0)
            addView(decline, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(accept, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }
        setContentView(
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(pad, pad, pad, pad)
                minimumWidth = (300 * resources.displayMetrics.density).toInt()
                addView(message, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                addView(buttons, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            },
        )
        // The window can pop up under a finger that was aiming at something else.
        accept.isEnabled = false
        decline.isEnabled = false
        accept.postDelayed({ accept.isEnabled = true; decline.isEnabled = true }, 600)

        watcher = Core.scope.launch(Dispatchers.Main) {
            Core.engine.pendingOffer.collect { o ->
                if (o == null) finish()
                else message.text = "${o.from} wants to send\n${o.name}\n${humanSize(o.size)}"
            }
        }
    }

    @Deprecated("Back must not dismiss the question")
    override fun onBackPressed() {}

    override fun onDestroy() {
        watcher?.cancel()
        super.onDestroy()
    }
}
