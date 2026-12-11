package com.simcity.agent

import android.os.Bundle
import android.view.Gravity
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

/**
 * Phase 1 minimal compilable launcher placeholder.
 * Permission controls, config persistence, and the 5-second local drag test belong to Phase 2+.
 */
class MainActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val placeholder = TextView(this).apply {
            text = getString(R.string.phase1_placeholder_text)
            gravity = Gravity.CENTER
            textSize = 18f
        }
        setContentView(placeholder)
    }
}
