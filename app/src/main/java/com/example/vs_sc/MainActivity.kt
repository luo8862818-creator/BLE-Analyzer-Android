package com.example.vs_sc

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import com.example.vs_sc.data.history.ExportFormat
import com.example.vs_sc.ui.AnalyzerApp
import com.example.vs_sc.ui.AnalyzerViewModel
import com.example.vs_sc.ui.theme.Vs_scTheme

class MainActivity : ComponentActivity() {
    private val model: AnalyzerViewModel by viewModels()
    private val permissions = registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if (allowed) model.startScan() else model.onPermissionDenied()
    }
    private val createCsv = registerForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) {
        model.finishExport(it, ExportFormat.CSV)
    }
    private val createJson = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) {
        model.finishExport(it, ExportFormat.JSON)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.light(android.graphics.Color.WHITE, android.graphics.Color.BLACK),
        )
        setContent {
            Vs_scTheme {
                AnalyzerApp(
                    model = model,
                    startScan = {
                        if (model.hasPermission) model.startScan() else permissions.launch(model.permission)
                    },
                    export = { format ->
                        model.prepareExport(format)?.let { filename ->
                            when (format) {
                                ExportFormat.CSV -> createCsv.launch(filename)
                                ExportFormat.JSON -> createJson.launch(filename)
                            }
                        }
                    },
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        model.onForeground()
    }

    override fun onStop() {
        model.onBackground()
        super.onStop()
    }
}
