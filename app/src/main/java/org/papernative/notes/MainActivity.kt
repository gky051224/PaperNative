package org.papernative.notes

import android.content.Context
import android.content.res.Configuration
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.ViewModelProvider
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalConfiguration
import java.util.Locale
import org.papernative.notes.ui.PaperApp

class MainActivity: ComponentActivity() {
    override fun attachBaseContext(newBase: Context) {
        val lang = newBase.getSharedPreferences("writing", 0).getString("language", "system") ?: "system"
        val config = Configuration(newBase.resources.configuration)
        config.setLocale(when (lang) {
            "zh" -> Locale.SIMPLIFIED_CHINESE
            "en" -> Locale.ENGLISH
            else -> Locale.getDefault()
        })
        val context = newBase.createConfigurationContext(config)
        super.attachBaseContext(context)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val model = ViewModelProvider(this)[EditorViewModel::class.java]
        setContent {
            val config = Configuration(resources.configuration)
            CompositionLocalProvider(LocalConfiguration provides config) {
                PaperApp(model)
            }
        }
    }
}
