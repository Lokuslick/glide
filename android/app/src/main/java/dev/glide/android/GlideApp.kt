package dev.glide.android

import android.app.Application
import dev.glide.android.agent.GlideAgentController

class GlideApp : Application() {
    lateinit var agentController: GlideAgentController
        private set

    override fun onCreate() {
        super.onCreate()
        agentController = GlideAgentController(this)
    }

    override fun onTerminate() {
        agentController.destroy()
        super.onTerminate()
    }
}
