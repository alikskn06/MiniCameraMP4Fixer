package com.albus.minicameramp4fixer

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.LaunchedEffect
import com.albus.minicameramp4fixer.core.AppState
import com.albus.minicameramp4fixer.core.LocaleHelper
import com.albus.minicameramp4fixer.service.ConversionService
import com.albus.minicameramp4fixer.ui.MiniFixerApp
import com.albus.minicameramp4fixer.ui.theme.MiniCameraMP4FixerTheme
import com.albus.minicameramp4fixer.ui.theme.isDarkTheme

/**
 * Tek Activity: SAF seçicileri, Galeri'den paylaşım (ACTION_SEND / SEND_MULTIPLE) ve
 * edge-to-edge Material 3 arayüzü barındırır.
 */
class MainActivity : ComponentActivity() {

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.wrapBaseContext(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppState.init(applicationContext)
        LocaleHelper.applyToApplication(this, LocaleHelper.getLanguagePref(this))
        enableEdgeToEdge()
        handleShareIntent(intent)
        handleOpenTabIntent(intent)
        setContent {
            val settings = AppState.settingsState
            val dark = isDarkTheme(settings.themeMode, isSystemInDarkTheme())
            LaunchedEffect(dark) {
                val transparent = android.graphics.Color.TRANSPARENT
                enableEdgeToEdge(
                    statusBarStyle = if (dark) {
                        SystemBarStyle.dark(transparent)
                    } else {
                        SystemBarStyle.light(transparent, transparent)
                    },
                    navigationBarStyle = if (dark) {
                        SystemBarStyle.dark(transparent)
                    } else {
                        SystemBarStyle.light(transparent, transparent)
                    }
                )
            }
            // Ekranı yalnızca "Ekranı açık tut" açıkken ve aktif dönüşüm varken açık tut.
            LaunchedEffect(settings.keepScreenOn, AppState.isRunning) {
                if (settings.keepScreenOn && AppState.isRunning) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }
            MiniCameraMP4FixerTheme(darkTheme = dark) {
                MiniFixerApp(activity = this)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShareIntent(intent)
        handleOpenTabIntent(intent)
    }

    override fun onDestroy() {
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun handleShareIntent(intent: Intent?) {
        if (intent == null) return
        val action = intent.action
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return
        val uris = mutableListOf<Uri>()
        if (action == Intent.ACTION_SEND) {
            intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let { uris.add(it) }
        } else {
            intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { uris.addAll(it) }
        }
        if (uris.isNotEmpty()) {
            AppState.addFromUris(applicationContext, uris)
        }
        intent.action = null
        intent.removeExtra(Intent.EXTRA_STREAM)
    }

    /** Bildirim tıklamasıyla gelen sekmeyi işler (AppState.requestedTab UI tarafından tüketilir). */
    private fun handleOpenTabIntent(intent: Intent?) {
        if (intent == null) return
        if (intent.action != ConversionService.ACTION_OPEN_QUEUE) return
        val tab = intent.getIntExtra(ConversionService.EXTRA_OPEN_TAB, AppState.TAB_QUEUE)
        AppState.requestTab(tab)
        intent.removeExtra(ConversionService.EXTRA_OPEN_TAB)
        intent.action = null
    }
}
