package com.rayru.localizador

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationServices
import org.json.JSONArray
import kotlin.math.ceil
import kotlin.math.max

/**
 * Mantém a localização fictícia publicada a cada segundo para:
 *  - provedores GPS e Rede do Android
 *  - Fused Location (Google Play Services), usado por WhatsApp, Maps etc.
 *
 * Recebe comandos do app (mapa) e do PC via adb:
 *   adb shell am broadcast -a com.rayru.localizador.SET -p com.rayru.localizador --es lat -8.76 --es lng -63.90
 *   adb shell am broadcast -a com.rayru.localizador.STOP -p com.rayru.localizador
 */
class MockLocationService : Service() {

    companion object {
        const val ACTION_SET = "com.rayru.localizador.SET"
        const val ACTION_ROUTE = "com.rayru.localizador.ROUTE"
        const val ACTION_STOP = "com.rayru.localizador.STOP"
        const val ACTION_IDLE = "com.rayru.localizador.IDLE"
        private const val CANAL = "localizador"
        private const val NOTIF_ID = 7

        @Volatile var ativo = false
        @Volatile var emRota = false
        @Volatile var lat = Double.NaN
        @Volatile var lng = Double.NaN

        fun comando(ctx: Context, i: Intent) {
            i.setClass(ctx, MockLocationService::class.java)
            ContextCompat.startForegroundService(ctx, i)
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var lm: LocationManager
    private lateinit var fused: FusedLocationProviderClient
    private val provedores = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
    private var provedoresProntos = false

    private var rota: List<DoubleArray> = emptyList()
    private var idx = 0
    private var repetir = false
    private var anterior: Location? = null

    private val receptor = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) = tratar(i)
    }

    private val tick = object : Runnable {
        override fun run() {
            avancarRota()
            publicar()
            handler.postDelayed(this, 1000)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        fused = LocationServices.getFusedLocationProviderClient(this)
        val filtro = IntentFilter().apply { addAction(ACTION_SET); addAction(ACTION_STOP) }
        ContextCompat.registerReceiver(this, receptor, filtro, ContextCompat.RECEIVER_EXPORTED)
        ativo = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!primeiroPlano()) return START_NOT_STICKY
        if (intent == null) {                       // sistema reiniciou o serviço
            val p = getSharedPreferences("loc", MODE_PRIVATE)
            if (p.contains("lat")) definir(p.getFloat("lat", 0f).toDouble(), p.getFloat("lng", 0f).toDouble())
        } else tratar(intent)
        return START_STICKY
    }

    private fun primeiroPlano(): Boolean = try {
        val tipo = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0
        ServiceCompat.startForeground(this, NOTIF_ID, notificacao(), tipo)
        true
    } catch (e: Exception) {
        stopSelf(); false
    }

    private fun num(i: Intent, k: String): Double =
        i.getStringExtra(k)?.replace(',', '.')?.toDoubleOrNull() ?: i.getDoubleExtra(k, Double.NaN)

    private fun tratar(i: Intent) {
        when (i.action) {
            ACTION_SET -> {
                val la = num(i, "lat"); val lo = num(i, "lng")
                if (!la.isNaN() && !lo.isNaN()) { rota = emptyList(); emRota = false; definir(la, lo) }
            }
            ACTION_ROUTE -> {
                val arr = JSONArray(i.getStringExtra("pontos") ?: "[]")
                val pts = (0 until arr.length()).map {
                    val p = arr.getJSONArray(it); doubleArrayOf(p.getDouble(0), p.getDouble(1))
                }
                if (pts.size >= 2) {
                    rota = interpolar(pts, i.getDoubleExtra("kmh", 5.0))
                    idx = 0; repetir = i.getBooleanExtra("repetir", false); emRota = true
                    definir(rota[0][0], rota[0][1])
                }
            }
            ACTION_STOP -> parar()
            ACTION_IDLE -> atualizarNotificacao()
        }
    }

    private fun definir(la: Double, lo: Double) {
        lat = la; lng = lo
        getSharedPreferences("loc", MODE_PRIVATE).edit()
            .putFloat("lat", la.toFloat()).putFloat("lng", lo.toFloat()).apply()
        prepararProvedores()
        handler.removeCallbacks(tick)
        handler.post(tick)
        atualizarNotificacao()
    }

    private fun avancarRota() {
        if (rota.isEmpty()) return
        if (idx < rota.size - 1) idx++
        else if (repetir) idx = 0
        else { rota = emptyList(); emRota = false; atualizarNotificacao(); return }
        lat = rota[idx][0]; lng = rota[idx][1]
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun prepararProvedores() {
        if (provedoresProntos) return
        for (p in provedores) {
            try { lm.removeTestProvider(p) } catch (_: Exception) {}
            try {
                // power = 1 (baixo), accuracy = 1 (fina)
                lm.addTestProvider(p, false, false, false, false, true, true, true, 1, 1)
                lm.setTestProviderEnabled(p, true)
            } catch (_: Exception) {}
        }
        try { fused.setMockMode(true) } catch (_: Exception) {}
        provedoresProntos = true
    }

    @SuppressLint("MissingPermission")
    private fun publicar() {
        if (lat.isNaN() || lng.isNaN()) return
        val agora = System.currentTimeMillis()
        val base = Location(LocationManager.GPS_PROVIDER).apply {
            latitude = lat; longitude = lng
            altitude = 90.0; accuracy = 4.5f
            time = agora; elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
            if (Build.VERSION.SDK_INT >= 26) { verticalAccuracyMeters = 3f; bearingAccuracyDegrees = 5f; speedAccuracyMetersPerSecond = 0.5f }
            anterior?.let { ant ->
                val d = ant.distanceTo(this)
                speed = d                       // metros por segundo (1 atualização/s)
                if (d > 0.5f) bearing = ant.bearingTo(this)
            }
        }
        anterior = base
        for (p in provedores) {
            try { lm.setTestProviderLocation(p, Location(base).apply { provider = p }) } catch (_: Exception) {}
        }
        try { fused.setMockLocation(Location(base).apply { provider = "fused" }) } catch (_: Exception) {}
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun parar() {
        handler.removeCallbacks(tick)
        for (p in provedores) {
            try { lm.setTestProviderEnabled(p, false) } catch (_: Exception) {}
            try { lm.removeTestProvider(p) } catch (_: Exception) {}
        }
        try { fused.setMockMode(false) } catch (_: Exception) {}
        provedoresProntos = false
        getSharedPreferences("loc", MODE_PRIVATE).edit().clear().apply()
        lat = Double.NaN; lng = Double.NaN; rota = emptyList(); emRota = false; anterior = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        handler.removeCallbacks(tick)
        try { unregisterReceiver(receptor) } catch (_: Exception) {}
        ativo = false
        super.onDestroy()
    }

    // --------------------------------------------------------------- rota
    private fun interpolar(pts: List<DoubleArray>, kmh: Double): List<DoubleArray> {
        val v = max(kmh, 0.5) / 3.6
        val saida = mutableListOf(pts[0])
        val r = FloatArray(1)
        for (k in 1 until pts.size) {
            val a = pts[k - 1]; val b = pts[k]
            Location.distanceBetween(a[0], a[1], b[0], b[1], r)
            val n = max(1, ceil(r[0] / v).toInt())
            for (i in 1..n) {
                val f = i.toDouble() / n
                saida += doubleArrayOf(a[0] + (b[0] - a[0]) * f, a[1] + (b[1] - a[1]) * f)
            }
        }
        return saida
    }

    // ------------------------------------------------------- notificação
    private fun notificacao(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CANAL) == null)
            nm.createNotificationChannel(NotificationChannel(CANAL, "Localização Fake 2027", NotificationManager.IMPORTANCE_LOW))
        val abrir = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val pararPi = PendingIntent.getService(
            this, 1, Intent(this, MockLocationService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE
        )
        val texto = when {
            lat.isNaN() -> "Aguardando um local"
            emRota -> "Em movimento: %.5f, %.5f".format(lat, lng)
            else -> "Fixo em %.5f, %.5f".format(lat, lng)
        }
        return Notification.Builder(this, CANAL)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setContentTitle("Localização fictícia ativa")
            .setContentText(texto)
            .setContentIntent(abrir)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Voltar ao real", pararPi).build())
            .build()
    }

    private fun atualizarNotificacao() {
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notificacao())
    }
}
