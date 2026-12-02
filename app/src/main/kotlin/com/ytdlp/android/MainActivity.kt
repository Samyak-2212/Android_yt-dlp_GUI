package com.ytdlp.android

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ytdlp.android.ui.navigation.AppNavigation
import com.ytdlp.android.ui.settings.SettingsViewModel
import com.ytdlp.android.ui.setup.SetupScreen
import com.ytdlp.android.ui.theme.YtDlpTheme
import com.ytdlp.android.util.UrlExtractor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    private val settingsViewModel: SettingsViewModel by viewModels()
    private var sharedUrl by mutableStateOf<String?>(null)
    private var sharedUrlEventId by mutableLongStateOf(0L)

    private val requestPermissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ -> }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val permissionsToRequest = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(
                    this@MainActivity,
                    Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
            if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
                if (ContextCompat.checkSelfPermission(
                        this@MainActivity,
                        Manifest.permission.WRITE_EXTERNAL_STORAGE
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                }
                if (ContextCompat.checkSelfPermission(
                        this@MainActivity,
                        Manifest.permission.READ_EXTERNAL_STORAGE
                    ) != PackageManager.PERMISSION_GRANTED
                ) {
                    add(Manifest.permission.READ_EXTERNAL_STORAGE)
                }
            }
        }
        if (permissionsToRequest.isNotEmpty()) {
            requestPermissionsLauncher.launch(permissionsToRequest.toTypedArray())
        }

        extractUrlFromIntent(intent)?.let { url ->
            sharedUrl = url
            sharedUrlEventId++
        }

        setContent {
            val themeMode by settingsViewModel.themeMode.collectAsStateWithLifecycle()
            val isSetupCompleteState by settingsViewModel.isSetupCompleteState.collectAsStateWithLifecycle()
            val systemDark = isSystemInDarkTheme()
            val darkTheme = when (themeMode) {
                "DARK" -> true
                "LIGHT" -> false
                else -> systemDark
            }

            DisposableEffect(darkTheme) {
                enableEdgeToEdge(
                    statusBarStyle = if (darkTheme) {
                        SystemBarStyle.dark(Color.TRANSPARENT)
                    } else {
                        SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
                    },
                    navigationBarStyle = if (darkTheme) {
                        SystemBarStyle.dark(Color.TRANSPARENT)
                    } else {
                        SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
                    }
                )
                onDispose {}
            }

            var ffmpegReady by remember { mutableStateOf<Boolean?>(null) }
            LaunchedEffect(Unit) {
                ffmpegReady = withContext(Dispatchers.IO) {
                    settingsViewModel.isFfmpegReady()
                }
            }

            YtDlpTheme(themeMode = themeMode) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    when {
                        ffmpegReady == null || (ffmpegReady == false && isSetupCompleteState == null) -> {
                            Box(modifier = Modifier.fillMaxSize())
                        }
                        isSetupCompleteState == false && ffmpegReady == false -> {
                            SetupScreen(
                                onComplete = {
                                    settingsViewModel.markSetupComplete()
                                }
                            )
                        }
                        else -> {
                            AppNavigation(
                                initialUrl = sharedUrl,
                                initialUrlTrigger = sharedUrlEventId,
                                onInitialUrlConsumed = { clearIncomingIntent() }
                            )
                        }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val url = extractUrlFromIntent(intent)
        if (url != null) {
            sharedUrl = url
            sharedUrlEventId++
        }
    }

    private fun clearIncomingIntent() {
        sharedUrl = null
        intent?.let { currentIntent ->
            currentIntent.action = null
            currentIntent.data = null
            currentIntent.removeExtra(Intent.EXTRA_TEXT)
            setIntent(currentIntent)
        }
    }

    private fun extractUrlFromIntent(intent: Intent?): String? {
        if (intent == null) return null
        return when (intent.action) {
            Intent.ACTION_SEND -> {
                intent.getStringExtra(Intent.EXTRA_TEXT)?.let { UrlExtractor.findUrlInText(it) }
            }
            Intent.ACTION_VIEW -> {
                intent.dataString?.trim()?.takeIf { UrlExtractor.isValidHttpUrl(it) }
                    ?: intent.dataString?.let { UrlExtractor.findUrlInText(it) }
            }
            else -> null
        }
    }
}
