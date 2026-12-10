package dev.liminspace.app

import android.os.Bundle
import android.provider.Settings
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.runtime.getValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import dagger.hilt.android.AndroidEntryPoint
import dev.liminspace.app.navigation.LiminSpaceRootScreen
import dev.liminspace.app.overlay.OverlayService
import dev.liminspace.app.setup.SetupGate
import dev.liminspace.core.ui.theme.LiminSpaceTheme
import dev.liminspace.domain.engine.EngineState
import dev.liminspace.domain.engine.VoiceEnginePort
import dev.liminspace.domain.settings.SettingsRepository
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : AppCompatActivity() {

    @Inject lateinit var settingsRepository: SettingsRepository
    @Inject lateinit var engine: VoiceEnginePort

    override fun onCreate(savedInstanceState: Bundle?) {
        // Replace the splash theme set in the manifest with the real Material You theme
        // before we call setContentView so we don't flash the wrong colors.
        setTheme(R.style.Theme_LiminSpace)
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        // Drive the floating-overlay service from the persisted flag. Starts when the user enables it
        // (the Home toggle has already secured the overlay permission); stops when disabled. The
        // service is foreground, so it keeps running after the activity goes to the background.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                combine(
                    settingsRepository.observe().map { it.floatingWindowEnabled }.distinctUntilChanged(),
                    engine.observeState(),
                ) { wanted, state ->
                    // Never surface the floating studio before setup is complete: the module must
                    // be installed and running (or ready with the master switch off).
                    wanted && (state is EngineState.Running || state is EngineState.ReadyDisabled)
                }
                    .distinctUntilChanged()
                    .collect { active ->
                        if (active && Settings.canDrawOverlays(this@MainActivity)) {
                            OverlayService.start(this@MainActivity)
                        } else {
                            OverlayService.stop(this@MainActivity)
                        }
                    }
            }
        }

        setContent {
            val settings by settingsRepository.observe().collectAsStateWithLifecycle(
                initialValue = settingsRepository.snapshot(),
            )

            LiminSpaceTheme(
                themeMode = settings.themeMode,
                useDynamicColor = settings.useDynamicColor,
            ) {
                SetupGate {
                    LiminSpaceRootScreen()
                }
            }
        }
    }
}
