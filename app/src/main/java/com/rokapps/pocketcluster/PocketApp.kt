package com.rokapps.pocketcluster

import android.app.Application
import com.rokapps.pocketcluster.core.ChatSession
import com.rokapps.pocketcluster.core.Cluster
import com.rokapps.pocketcluster.core.agent.Agent

class PocketApp : Application() {
    lateinit var cluster: Cluster
        private set
    lateinit var agent: Agent
        private set
    lateinit var chat: ChatSession
        private set

    override fun onCreate() {
        super.onCreate()
        cluster = Cluster(this)
        agent = Agent(this, cluster)
        chat = ChatSession(cluster)
    }
}
