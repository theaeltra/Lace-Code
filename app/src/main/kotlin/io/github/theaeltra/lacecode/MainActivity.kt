package io.github.theaeltra.lacecode

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.theaeltra.lacecode.editor.EditorTestScreen
import io.github.theaeltra.lacecode.editor.EditorTestViewModel
import io.github.theaeltra.lacecode.host.Termux
import io.github.theaeltra.lacecode.setup.SetupActions
import io.github.theaeltra.lacecode.setup.SetupScreen
import io.github.theaeltra.lacecode.theme.LaceTheme

class MainActivity : ComponentActivity(), SetupActions {
    private val host by lazy { (application as LaceApp).host }
    private val editorTest: EditorTestViewModel by viewModels()

    private val permissionRequest =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            host.onPermissionAnswer(granted, shouldShowRequestPermissionRationale(Termux.PERMISSION))
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        val bars = SystemBarStyle.dark(Color.TRANSPARENT)
        enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
        super.onCreate(savedInstanceState)
        setContent {
            val state by host.state.collectAsStateWithLifecycle()
            var testing by rememberSaveable { mutableStateOf(false) }
            LaceTheme {
                if (testing) {
                    val leave = {
                        testing = false
                        editorTest.close()
                    }
                    BackHandler(onBack = leave)
                    EditorTestScreen(editorTest, window, ::copyResult, leave)
                } else {
                    SetupScreen(state, this, onTestEditor = { testing = true })
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        host.visible = true
    }

    override fun onStop() {
        host.visible = false
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        host.refresh()
    }

    override fun askPermission() = permissionRequest.launch(Termux.PERMISSION)

    override fun openAppSettings() =
        open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))

    override fun openLink(url: String) = open(Intent(Intent.ACTION_VIEW, Uri.parse(url)))

    override fun openTermux() {
        Termux(this).launchIntent()?.let(::open)
    }

    override fun copyAndOpenTermux() {
        copy(Termux.SETUP_COMMAND)
        openTermux()
    }

    override fun connect() = host.connect()

    override fun copyLog() {
        copy(host.state.value.log.joinToString("\n"))
        Toast.makeText(this, R.string.log_copied, Toast.LENGTH_SHORT).show()
    }

    private fun copyResult(text: String) {
        copy(text)
        Toast.makeText(this, R.string.result_copied, Toast.LENGTH_SHORT).show()
    }

    private fun copy(text: String) {
        getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newPlainText(getString(R.string.app_name), text))
    }

    private fun open(intent: Intent) {
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.nothing_opens_this, Toast.LENGTH_LONG).show()
        }
    }
}
