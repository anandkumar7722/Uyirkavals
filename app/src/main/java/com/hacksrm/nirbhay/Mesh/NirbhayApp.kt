package com.hacksrm.nirbhay.Mesh

import android.app.Application
import android.util.Log
import com.hacksrm.nirbhay.NearbyMesh
import com.hacksrm.nirbhay.LocationHelper

class NirbhayApp : Application() {

    override fun onCreate() {
        super.onCreate()

        // Initialize Nearby Connections mesh (no API key needed)
        NearbyMesh.init(this)
        LocationHelper.init(this)

        Log.d("NirbhayApp", "NearbyMesh + LocationHelper initialized")
    }
}
