package io.github.alejandro12120.vela

import android.app.Application
import io.github.alejandro12120.vela.servers.SessionHolder

class VelaApplication : Application() {
    lateinit var session: SessionHolder
        private set

    override fun onCreate() {
        super.onCreate()
        session = SessionHolder(this)
    }
}
