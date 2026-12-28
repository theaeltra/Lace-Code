package io.github.theaeltra.lacecode

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.KeyEvent
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import io.github.theaeltra.lacecode.editor.EditorTestScreen
import io.github.theaeltra.lacecode.editor.EditorTestViewModel
import io.github.theaeltra.lacecode.host.Termux
import io.github.theaeltra.lacecode.setup.SetupActions
import io.github.theaeltra.lacecode.setup.SetupScreen
import io.github.theaeltra.lacecode.theme.LaceTheme
import io.github.theaeltra.lacecode.workbench.Page
import io.github.theaeltra.lacecode.workbench.WorkbenchScreen

class MainActivity : ComponentActivity(), SetupActions {
    private val host by lazy { (application as LaceApp).host }
    private val workbench by lazy { (application as LaceApp).workbench }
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
            LaceTheme {
                when {
                    workbench.page == Page.EditorTest -> {
                        val leave = {
                            workbench.page = Page.Main
                            editorTest.close()
                        }
                        BackHandler(onBack = leave)
                        EditorTestScreen(editorTest, window, ::copyResult, leave)
                    }
                    !workbench.isLoaded -> Unit
                    workbench.needsSetup -> SetupScreen(workbench.hostState, this, onTestEditor = ::testEditor)
                    workbench.page == Page.Connection -> {
                        val leave = { workbench.page = Page.Main }
                        BackHandler(onBack = leave)
                        SetupScreen(workbench.hostState, this, onTestEditor = ::testEditor, onBack = leave)
                    }
                    else -> WorkbenchScreen(workbench)
                }
            }
        }
    }

    private fun testEditor() {
        workbench.page = Page.EditorTest
    }

    /** Sees each key before the views, so that shortcuts work wherever the focus is. */
    @SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean =
        workbench.keys.dispatch(event) { super.dispatchKeyEvent(it) }

    override fun onStart() {
        super.onStart()
        host.visible = true
    }

    override fun onStop() {
        workbench.flush()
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
