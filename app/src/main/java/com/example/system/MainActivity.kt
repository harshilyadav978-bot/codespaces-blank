package com.example.system

import android.app.Activity
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale

class MainActivity : Activity(), TextToSpeech.OnInitListener {
    private var tts: TextToSpeech? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        tts = TextToSpeech(this, this)

        val layout = LinearLayout(this)
        layout.orientation = LinearLayout.VERTICAL
        layout.gravity = Gravity.CENTER

        val title = TextView(this)
        title.text = "SYSTEM ONLINE"
        title.textSize = 32f
        title.gravity = Gravity.CENTER

        val button = Button(this)
        button.text = "TALK"
        button.setOnClickListener {
            tts?.speak("System online, sir", TextToSpeech.QUEUE_FLUSH, null, "sys")
        }

        layout.addView(title)
        layout.addView(button)
        setContentView(layout)
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) tts?.language = Locale.US
    }
}
