package com.dispatch.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.IBinder
import org.json.JSONObject

class LocationService : Service(), LocationListener {
    private var lm: LocationManager? = null
    override fun onBind(i: Intent?): IBinder? = null
    override fun onCreate() {
        super.onCreate()
        val ch = NotificationChannel("loc", "On duty", NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        val n: Notification = Notification.Builder(this, "loc").setContentTitle("Dispatch — on duty")
            .setContentText("Sharing location with dispatch").setSmallIcon(android.R.drawable.ic_menu_mylocation).build()
        startForeground(1, n)
        lm = getSystemService(LocationManager::class.java)
        try { lm?.requestLocationUpdates(LocationManager.GPS_PROVIDER, 30000L, 25f, this) } catch (e: SecurityException) { }
        try { lm?.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 30000L, 25f, this) } catch (e: SecurityException) { }
    }
    override fun onLocationChanged(loc: Location) {
        val b = JSONObject().put("lat", loc.latitude).put("lng", loc.longitude)
        Api.call(this, "POST", "/api/unit/location", b) { _, _ -> }
    }
    @Deprecated("legacy") override fun onStatusChanged(p: String?, s: Int, e: Bundle?) {}
    override fun onProviderEnabled(p: String) {}
    override fun onProviderDisabled(p: String) {}
    override fun onDestroy() { try { lm?.removeUpdates(this) } catch (e: Exception) { }; super.onDestroy() }
}
