package com.rokapps.pocketcluster

import android.app.Application
import com.rokapps.pocketcluster.core.Cluster

class PocketApp : Application() {
    lateinit var cluster: Cluster
        private set

    override fun onCreate() {
        super.onCreate()
        cluster = Cluster(this)
    }
}
