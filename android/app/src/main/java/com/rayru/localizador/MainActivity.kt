package com.rayru.localizador

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AppOpsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : Activity() {

    private lateinit var web: WebView

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this)
        setContentView(web)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.webViewClient = WebViewClient()
        web.addJavascriptInterface(Ponte(applicationContext), "App")
        web.loadUrl("file:///android_asset/index.html")

        pedirPermissoes()
        tratarAutostart(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        tratarAutostart(intent)
    }

    /** Aberto pelo programa do PC: liga o serviço (para receber comandos) e sai da frente. */
    private fun tratarAutostart(i: Intent?) {
        if (i?.getBooleanExtra("autostart", false) == true && temPermissaoLocal()) {
            MockLocationService.comando(this, Intent(MockLocationService.ACTION_IDLE))
            moveTaskToBack(true)
        }
    }

    private fun temPermissaoLocal() =
        checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun pedirPermissoes() {
        val faltando = mutableListOf<String>()
        if (!temPermissaoLocal()) {
            faltando += Manifest.permission.ACCESS_FINE_LOCATION
            faltando += Manifest.permission.ACCESS_COARSE_LOCATION
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) faltando += Manifest.permission.POST_NOTIFICATIONS
        if (faltando.isNotEmpty()) requestPermissions(faltando.toTypedArray(), 1)
    }

    /** Ponte chamada pelo JavaScript do mapa (window.App). */
    class Ponte(private val ctx: Context) {

        private fun ok(): String = JSONObject().put("ok", true).toString()

        private fun erro(msg: String): String = JSONObject().put("ok", false)
            .put("erros", JSONArray().put(JSONObject().put("alvo", "").put("msg", msg))).toString()

        private fun checar(): String? {
            if (ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED)
                return "Permita o acesso à localização para o Localizador (Configurações › Apps › Localizador › Permissões)."
            if (!mockPermitido(ctx))
                return "Ative em Configurações › Opções do desenvolvedor › “Selecionar app de local fictício” › Localizador."
            return null
        }

        @JavascriptInterface
        fun set(lat: Double, lng: Double): String {
            checar()?.let { return erro(it) }
            MockLocationService.comando(
                ctx, Intent(MockLocationService.ACTION_SET).putExtra("lat", lat).putExtra("lng", lng)
            )
            return ok()
        }

        @JavascriptInterface
        fun route(pontosJson: String, kmh: Double, repetir: Boolean): String {
            checar()?.let { return erro(it) }
            MockLocationService.comando(
                ctx, Intent(MockLocationService.ACTION_ROUTE)
                    .putExtra("pontos", pontosJson).putExtra("kmh", kmh).putExtra("repetir", repetir)
            )
            return ok()
        }

        @JavascriptInterface
        fun stop(): String {
            if (MockLocationService.ativo)
                MockLocationService.comando(ctx, Intent(MockLocationService.ACTION_STOP))
            return ok()
        }

        @JavascriptInterface
        fun status(): String = JSONObject()
            .put("app", true)
            .put("mockPermitido", mockPermitido(ctx))
            .put("ativo", MockLocationService.ativo && !MockLocationService.lat.isNaN())
            .put("emRota", MockLocationService.emRota)
            .put("lat", if (MockLocationService.lat.isNaN()) JSONObject.NULL else MockLocationService.lat)
            .put("lng", if (MockLocationService.lng.isNaN()) JSONObject.NULL else MockLocationService.lng)
            .toString()
    }

    companion object {
        /** O usuário escolheu este app em "Selecionar app de local fictício"? */
        fun mockPermitido(ctx: Context): Boolean {
            val ops = ctx.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
            val modo = if (Build.VERSION.SDK_INT >= 29)
                ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_MOCK_LOCATION, Process.myUid(), ctx.packageName)
            else @Suppress("DEPRECATION") ops.checkOpNoThrow(AppOpsManager.OPSTR_MOCK_LOCATION, Process.myUid(), ctx.packageName)
            return modo == AppOpsManager.MODE_ALLOWED
        }
    }
}
