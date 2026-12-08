package com.musicstudiopro

import androidx.appcompat.app.AppCompatActivity

/** Debug-only lifecycle host; absent from release APK. */
class ProcessingProbeActivity:AppCompatActivity() {
    @Volatile var stopped=false
        private set
    override fun onStart() { super.onStart();stopped=false }
    override fun onStop() { stopped=true;super.onStop() }
}
