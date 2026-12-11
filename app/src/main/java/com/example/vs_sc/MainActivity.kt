package com.example.vs_sc

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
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
    private val localNetwork = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        model.finishMqttConnection(it)
    }
    private var pendingSm02Address: String? = null
    private val bluetoothConnect = registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        val address = pendingSm02Address
        pendingSm02Address = null
        if (allowed && address != null) model.connectSm02(address)
        else if (!allowed) model.onGattPermissionDenied()
    }
    private val createCsv = registerForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) {
        model.finishExport(it, ExportFormat.CSV)
    }
    private val createJson = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) {
        model.finishExport(it, ExportFormat.JSON)
    }
    private val createRecording = registerForActivityResult(ActivityResultContracts.CreateDocument("application/x-ndjson")) {
        model.finishRecordingExport(it)
    }
    private val createDiagnostics = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) {
        model.finishDiagnosticsExport(it)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingSm02Address = savedInstanceState?.getString("pendingSm02Address")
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
                    connectMqtt = { address, username, password ->
                        if (model.prepareMqtt(address, username, password)) {
                            if (Build.VERSION.SDK_INT >= 37 && checkSelfPermission(Manifest.permission.ACCESS_LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED) {
                                localNetwork.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
                            } else {
                                model.finishMqttConnection(true)
                            }
                        }
                    },
                    exportRecording = { createRecording.launch(it) },
                    exportDiagnostics = { createDiagnostics.launch(it) },
                    connectSm02 = { address ->
                        if (Build.VERSION.SDK_INT >= 31 &&
                            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
                        ) {
                            pendingSm02Address = address
                            bluetoothConnect.launch(Manifest.permission.BLUETOOTH_CONNECT)
                        } else model.connectSm02(address)
                    },
                )
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("pendingSm02Address", pendingSm02Address)
        super.onSaveInstanceState(outState)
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
