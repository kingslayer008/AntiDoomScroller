package com.antidoomscroller

import android.app.Application
import android.content.Context
import com.antidoomscroller.data.AppRepository
import com.antidoomscroller.data.LocalStore
import com.antidoomscroller.enforcement.EnforcementController
import com.antidoomscroller.enforcement.TrustedClock

/** Process-wide graph. The accessibility service and activity share these instances. */
object AppGraph {
    lateinit var appContext: Context
        private set
    lateinit var store: LocalStore
        private set
    lateinit var clock: TrustedClock
        private set
    lateinit var controller: EnforcementController
        private set
    lateinit var repository: AppRepository
        private set

    @Volatile
    private var initialized = false

    fun init(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            val application = context.applicationContext as Application
            appContext = application
            store = LocalStore(application)
            clock = TrustedClock(application)
            controller = EnforcementController(application, store, clock)
            repository = AppRepository(application, store, clock)
            controller.start()
            repository.start()
            initialized = true
        }
    }
}
