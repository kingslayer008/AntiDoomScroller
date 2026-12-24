package com.antidoomscroller

import android.app.Application

class AntiDoomApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        AppGraph.init(this)
    }
}
