package com.mal7othify.basar

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat

class MainActivity : ComponentActivity() {
    private var permissionGranted by mutableStateOf(false)

    // Set after a denial when the system will no longer show the request
    // dialog ("Don't ask again", or the second denial on API 30+): the only
    // way forward is the app's settings page.
    private var permissionPermanentlyDenied by mutableStateOf(false)

    private val requestPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { isGranted ->
            permissionGranted = isGranted
            permissionPermanentlyDenied =
                !isGranted &&
                !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        permissionGranted = hasCameraPermission()
        if (!permissionGranted) {
            requestPermissionLauncher.launch(Manifest.permission.CAMERA)
        }

        setContent {
            MaterialTheme {
                if (permissionGranted) {
                    // Intent-extra deep link:
                    //   adb shell am start ... -e demo filament
                    val initialScreen = remember { DemoScreen.fromDeepLink(intent.getStringExtra("demo")) }
                    // All demos run on SpatialView2, which creates its own
                    // Filament + ARCore stack and runs ARCore's install flow
                    // against this Activity when the APK is missing.
                    App(initialScreen = initialScreen)
                } else {
                    PermissionScreen(
                        permanentlyDenied = permissionPermanentlyDenied,
                        onRequestPermission = {
                            requestPermissionLauncher.launch(Manifest.permission.CAMERA)
                        },
                        onOpenSettings = ::openAppSettings,
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // The user may have granted the permission from Settings.
        if (!permissionGranted && hasCameraPermission()) {
            permissionGranted = true
            permissionPermanentlyDenied = false
        }
    }

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun openAppSettings() {
        startActivity(
            Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", packageName, null),
            ),
        )
    }
}

// Demo-only permission UI. The library leaves permission handling to the
// host app; SpatialView2 reports EngineError.PermissionDenied if the
// session starts without camera access.
@Composable
fun PermissionScreen(
    permanentlyDenied: Boolean,
    onRequestPermission: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .padding(32.dp),
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                "Camera Permission Required",
                style = MaterialTheme.typography.headlineMedium,
                color = MaterialTheme.colorScheme.primary,
            )

            Spacer(Modifier.height(16.dp))

            Text(
                if (permanentlyDenied) {
                    "Camera access was denied. Enable the Camera permission for this app in Settings to use AR."
                } else {
                    "This app needs camera access to display AR content."
                },
                style = MaterialTheme.typography.bodyMedium,
            )

            Spacer(Modifier.height(24.dp))

            if (permanentlyDenied) {
                Button(onClick = onOpenSettings) {
                    Text("Open Settings")
                }
            } else {
                Button(onClick = onRequestPermission) {
                    Text("Grant Permission")
                }
            }
        }
    }
}
