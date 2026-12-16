package com.ks.utility.playbackengine.sample

import android.app.Activity
import android.os.Bundle
import android.util.Log
import android.widget.TextView
import com.ks.utility.playbackengine.android.ExoPlayerEngine
import com.ks.utility.playbackengine.player.MediaRef

/** Creates the engine, shows what it can play, and opens the link it was started with. */
class MainActivity : Activity() {
    private var engine: ExoPlayerEngine? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val created = ExoPlayerEngine(this).also { engine = it }
        val text = created.capabilities().toString()
        Log.i("sample-host", text)
        setContentView(TextView(this).apply { this.text = text })
        intent?.dataString?.let { created.open(MediaRef(it, "sample")) }
    }

    override fun onDestroy() {
        engine?.release()
        engine = null
        super.onDestroy()
    }
}
