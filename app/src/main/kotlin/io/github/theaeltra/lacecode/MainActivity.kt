package io.github.theaeltra.lacecode

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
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
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.core.content.IntentCompat
import io.github.theaeltra.lacecode.editor.EditorTestScreen
import io.github.theaeltra.lacecode.editor.EditorTestViewModel
import io.github.theaeltra.lacecode.host.Connection
import io.github.theaeltra.lacecode.host.HostClient
import io.github.theaeltra.lacecode.host.Problem
import io.github.theaeltra.lacecode.host.ServerClient
import io.github.theaeltra.lacecode.host.Termux
import io.github.theaeltra.lacecode.setup.SetupActions
import io.github.theaeltra.lacecode.setup.SetupScreen
import io.github.theaeltra.lacecode.theme.LaceTheme
import io.github.theaeltra.lacecode.theme.contrast
import io.github.theaeltra.lacecode.workbench.LicensesScreen
import io.github.theaeltra.lacecode.workbench.Page
import io.github.theaeltra.lacecode.workbench.QuestionDialog
import io.github.theaeltra.lacecode.workbench.ServerScreen
import io.github.theaeltra.lacecode.workbench.SettingsFileScreen
import io.github.theaeltra.lacecode.workbench.SettingsScreen
import io.github.theaeltra.lacecode.workbench.ShortcutsScreen
import io.github.theaeltra.lacecode.workbench.SystemScreens
import io.github.theaeltra.lacecode.workbench.Workbench
import io.github.theaeltra.lacecode.workbench.WorkbenchScreen

class MainActivity : ComponentActivity(), SetupActions {
    private val host by lazy { (application as LaceApp).host }
    private val workbench get() = (application as LaceApp).workbench
    private val editorTest: EditorTestViewModel by viewModels()

    private val permissionRequest =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            host.onPermissionAnswer(granted, shouldShowRequestPermissionRationale(Termux.PERMISSION))
        }

    private val notificationRequest =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) workbench.agentWork.onAllowed()
        }

    private val pickFiles =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            workbench.transfers.onFilesPicked(uris)
        }

    private val pickImages =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            workbench.onImagesPicked(uris)
        }

    private val pickExtension =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            workbench.onExtensionPicked(uri)
        }

    private val pickFolder =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
            workbench.transfers.onFolderPicked(tree)
        }

    /** With a more exact type, Android would add its own ending to names it does not know. */
    private val createFile =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
            workbench.transfers.onFileCreated(uri)
        }

    private val screens = object : SystemScreens {
        override fun pickFiles() = orExplain { pickFiles.launch(arrayOf("*/*")) }

        override fun pickImages() = orExplain { pickImages.launch(arrayOf("image/*")) }

        override fun pickExtension() = orExplain { pickExtension.launch(arrayOf("*/*")) }

        override fun pickFolder() = orExplain { pickFolder.launch(null) }

        override fun createFile(name: String) = orExplain { createFile.launch(name) }

        override fun openLink(url: String) = this@MainActivity.openLink(url)

        override fun askNotifications() {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                notificationRequest.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        override fun share(intent: Intent) = open(Intent.createChooser(intent, null))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        showBars(isOnLight = false)
        super.onCreate(savedInstanceState)
        workbench.transfers.system = screens
        if (savedInstanceState == null) receive(intent)
        setContent {
            val workbench = workbench
            // Nothing that is shown of one machine may stay for another.
            key(workbench) { Content(workbench) }
        }
    }

    @Composable
    private fun Content(workbench: Workbench) {
        val themes = workbench.themes
        val isSystemDark = isSystemInDarkTheme()
        LaunchedEffect(isSystemDark) { themes.onSystem(isSystemDark) }
        val behindBars = themes.current.colors["titleBar.activeBackground"]
        LaunchedEffect(behindBars) { showBars(isOnLight = contrast(ComposeColor.Black, behindBars) > 9) }
        LaceTheme(themes.current) {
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
                workbench.needsSetup -> ConnectionScreen(workbench, onBack = null)
                workbench.page == Page.Connection -> {
                    val leave = { workbench.page = Page.Main }
                    BackHandler(onBack = leave)
                    ConnectionScreen(workbench, onBack = leave)
                }
                workbench.page == Page.Settings -> {
                    BackHandler(onBack = workbench::leavePage)
                    SettingsScreen(workbench)
                }
                workbench.page == Page.SettingsFile -> {
                    BackHandler(onBack = workbench::leavePage)
                    SettingsFileScreen(workbench)
                }
                workbench.page == Page.Shortcuts -> {
                    BackHandler(onBack = workbench::leavePage)
                    ShortcutsScreen(workbench)
                }
                workbench.page == Page.Licenses -> LicensesScreen(workbench)
                else -> WorkbenchScreen(workbench)
            }
            (workbench.host as? ServerClient)?.let { client ->
                workbench.hostState.question?.let { QuestionDialog(client, it) }
            }
        }
    }

    /** What is needed before anything can be opened. A server needs a working connection to Termux first. */
    @Composable
    private fun ConnectionScreen(workbench: Workbench, onBack: (() -> Unit)?) {
        if (workbench.server == null) {
            SetupScreen(workbench.hostState, this, onTestEditor = ::testEditor, onBack = onBack)
            return
        }
        val phone by host.state.collectAsState()
        if (!phone.readyToConnect || workbench.hostState.connection == Connection.Failed(Problem.NoTermux)) {
            val leave = onBack ?: { workbench.servers.switchTo(null) }
            SetupScreen(phone, this, onTestEditor = ::testEditor, onBack = leave)
        } else {
            ServerScreen(workbench, onCopyLog = { copyLog(workbench.host) }, onBack = onBack)
        }
    }

    /** The clock and the buttons of Android are drawn on the app, dark on a light color. */
    private fun showBars(isOnLight: Boolean) {
        val bars = if (isOnLight) {
            SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
        } else {
            SystemBarStyle.dark(Color.TRANSPARENT)
        }
        enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
    }

    override fun onDestroy() {
        if (workbench.transfers.system === screens) workbench.transfers.system = null
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        receive(intent)
    }

    /** A tap on a notification, or files or text that another app shares with this one. */
    private fun receive(intent: Intent) {
        // Opening the app from Recents repeats the intent that started it.
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        if (intent.action == SHOW_AGENT) {
            workbench.showAgent(intent.getStringExtra(EXTRA_SESSION))
            return
        }
        val uris = when (intent.action) {
            Intent.ACTION_SEND ->
                listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
            Intent.ACTION_SEND_MULTIPLE ->
                IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
            else -> return
        }
        workbench.transfers.onShared(
            uris,
            intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString(),
            intent.getStringExtra(Intent.EXTRA_SUBJECT),
        )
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
        workbench.host.visible = true
        workbench.agentWork.onVisible(true)
        workbench.onVisible(true)
    }

    override fun onStop() {
        workbench.flush()
        host.visible = false
        workbench.host.visible = false
        workbench.agentWork.onVisible(false)
        workbench.onVisible(false)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        host.refresh()
        if (workbench.server != null) workbench.host.refresh()
        workbench.project?.git?.refresh()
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

    override fun copyLog() = copyLog(host)

    private fun copyLog(host: HostClient) {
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

    private fun open(intent: Intent) = orExplain { startActivity(intent) }

    private fun orExplain(launch: () -> Unit) {
        try {
            launch()
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.nothing_opens_this, Toast.LENGTH_LONG).show()
        }
    }

    companion object {
        /** Opens a conversation with an agent, named by [EXTRA_SESSION]. */
        const val SHOW_AGENT = "io.github.theaeltra.lacecode.SHOW_AGENT"
        const val EXTRA_SESSION = "session"
    }
}
