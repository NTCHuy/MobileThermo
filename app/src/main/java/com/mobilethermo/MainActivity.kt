package com.mobilethermo

import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.mobilethermo.ui.ThermoDashboardScreen
import com.mobilethermo.ui.theme.ThermoTheme
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val viewModel: MobileThermoViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        setContent {
            ThermoTheme {
                val uiState by viewModel.uiState.collectAsStateWithLifecycle()
                ThermoDashboardScreen(
                    state = uiState,
                    onToggleUnit = viewModel::toggleUnit,
                    onZero = viewModel::zeroCalibrate,
                    onSweep = viewModel::triggerCarrierSweep,
                    onAcousticToggle = viewModel::setAcousticEnabled,
                    onThermalRcToggle = viewModel::setThermalRcEnabled,
                    onAcousticDenied = viewModel::onAcousticPermissionDenied,
                    onStartCalibration = viewModel::startCalibration,
                    onCancelCalibration = viewModel::cancelCalibration,
                    onClearCalibration = viewModel::clearCalibration,
                    onExportCsv = {
                        lifecycleScope.launch {
                            viewModel.buildCsvShareIntent()?.let { shareIntent ->
                                startActivity(Intent.createChooser(shareIntent, "Export CSV"))
                            }
                        }
                    }
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        viewModel.onForeground()
    }

    override fun onStop() {
        viewModel.onBackground()
        super.onStop()
    }
}
