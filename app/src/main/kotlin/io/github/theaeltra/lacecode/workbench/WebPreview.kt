package io.github.theaeltra.lacecode.workbench

import android.annotation.SuppressLint
import android.content.Context
import android.content.MutableContextWrapper
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.net.http.SslError
import android.util.Base64
import android.view.View.MeasureSpec
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.theaeltra.lacecode.R
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** What a page asks with `alert`, `confirm`, or `prompt`. It stands still until the answer. */
internal class PageDialog(
    val text: String,
    val isQuestion: Boolean,
    /** What the input starts with. Null when there is none. */
    val input: String?,
    private val result: JsResult,
) {
    fun accept(text: String) {
        if (result is JsPromptResult) result.confirm(text) else result.confirm()
    }

    fun decline() = result.cancel()
}

/** An answer for the agent. */
private fun problem(text: String): JSONObject = JSONObject().put("error", text)

/**
 * The website that the user is building, in the place of the editor. An agent uses the same page.
 * Only addresses of this phone open in it. The page gets no way into the app.
 *
 * Only for the main thread.
 */
internal class WebPreview(
    private val context: Context,
    private val scope: CoroutineScope,
    private val notices: Notices,
    /** Makes the editor's place free. */
    private val onShow: () -> Unit,
    private val openOutside: (String) -> Unit,
) {
    var isOpen by mutableStateOf(false)
        private set

    /** Null until the first page. */
    var view by mutableStateOf<WebView?>(null)
        private set
    var address by mutableStateOf("")
        private set
    var isLoading by mutableStateOf(false)
        private set

    /** Why the page did not open, in the words of the WebView. */
    var failure by mutableStateOf<String?>(null)
        private set
    var canGoBack by mutableStateOf(false)
        private set
    var dialog by mutableStateOf<PageDialog?>(null)
        private set

    /** The steps of agents, one at a time. */
    private val turns = Mutex()
    private var working: Job? = null

    /** What the page wrote since the agent was last told. */
    private val console = ArrayDeque<String>()
    private val script by lazy {
        context.assets.open("web/page.js").use { it.readBytes().decodeToString() }.trim()
    }

    /** Without a [text] the last address opens again. */
    fun open(text: String? = null) {
        if (text == null) {
            show()
            if (view == null && address.isNotEmpty()) load(address)
            return
        }
        if (text.isBlank()) return
        val target = addressOf(text)
        if (isLocal(target)) load(target) else refuse(target)
    }

    fun reload() {
        val page = view
        if (page == null) {
            if (address.isNotEmpty()) load(address)
            return
        }
        failure = null
        isLoading = true
        page.reload()
    }

    fun goBack() {
        failure = null
        view?.goBack()
    }

    fun openInBrowser() {
        if (address.isNotEmpty()) openOutside(address)
    }

    /** Null declines. */
    fun answer(text: String?) {
        val asked = dialog ?: return
        dialog = null
        if (text != null) asked.accept(text) else asked.decline()
    }

    /** The address stays for the next time. */
    fun close() {
        if (!isOpen) return
        isOpen = false
        working?.cancel()
        drop()
    }

    /** Another project has another website. */
    fun forget() {
        close()
        address = ""
    }

    private fun drop() {
        answer(null)
        val page = view ?: return
        view = null
        isLoading = false
        failure = null
        canGoBack = false
        console.clear()
        (page.parent as? ViewGroup)?.removeView(page)
        page.destroy()
    }

    private fun show() {
        onShow()
        isOpen = true
    }

    /** False when this phone has no WebView. */
    private fun load(target: String): Boolean {
        show()
        val page = view ?: try {
            create()
        } catch (_: RuntimeException) {
            // Android throws several kinds when the package is missing, turned off, or being updated.
            notices.show(Message(R.string.website_unavailable))
            return false
        }
        view = page
        console.clear()
        address = target
        failure = null
        isLoading = true
        page.loadUrl(target)
        return true
    }

    private fun refuse(target: String) = notices.show(
        Message(R.string.website_only_local, target),
        NoticeAction(R.string.open_in_browser) { openOutside(target) },
    )

    // Websites need scripts. The page reaches neither files nor an interface of the app.
    @SuppressLint("SetJavaScriptEnabled")
    private fun create() = WebView(MutableContextWrapper(context)).apply {
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.useWideViewPort = true
        settings.loadWithOverviewMode = true
        settings.builtInZoomControls = true
        settings.displayZoomControls = false
        webViewClient = Client()
        webChromeClient = Chrome()
    }

    private fun note(line: String) {
        if (console.size == MAX_CONSOLE) console.removeFirst()
        console += line
    }

    /** Does one step of an agent and tells what the page looks like then. */
    suspend fun perform(step: JSONObject): JSONObject = turns.withLock {
        // An open question would hold up the page.
        answer("")
        val work = scope.async { take(step) }
        working = work
        try {
            withTimeoutOrNull(STEP_MS) { work.await() } ?: problem("The page did not answer in time.")
        } catch (_: CancellationException) {
            // Either the page was closed, or nobody waits for the answer any more.
            currentCoroutineContext().ensureActive()
            problem(CLOSED)
        } finally {
            work.cancel()
            working = null
        }
    }

    private suspend fun take(step: JSONObject): JSONObject {
        when (step.optString("action")) {
            "open" -> {
                val target = step.optString("url")
                if (!isLocal(target)) return problem("Only pages of localhost open here.")
                if (!load(target)) return problem("Android System WebView is missing or turned off.")
            }
            "click", "type", "scroll" -> {
                val done = run(step)
                if (done.has("error")) return done
            }
        }
        val page = view ?: return problem(CLOSED)
        settle(page)
        failure?.let { return problem("$address did not open: $it. Is the server running?") }
        val answer = run(JSONObject().put("action", "read"))
        if (answer.has("error")) return answer
        if (step.optString("action") == "screenshot") {
            answer.put("image", picture(page) ?: return problem("The picture could not be taken."))
        }
        answer.put("url", page.url ?: address).put("console", JSONArray(console.toList()))
        console.clear()
        return answer
    }

    /** Waits until the page has loaded and its scripts had a moment to draw. */
    private suspend fun settle(page: WebView) {
        giveSize(page)
        delay(SETTLE_MS)
        withTimeoutOrNull(LOAD_MS) { while (isLoading) delay(50) }
        delay(SETTLE_MS)
    }

    /** Behind a full terminal the page is not on the screen, but its layout needs a size. */
    private fun giveSize(page: WebView) {
        if (page.width > 0 && page.height > 0) return
        val density = context.resources.displayMetrics.density
        val width = (412 * density).toInt()
        val height = (800 * density).toInt()
        page.measure(
            MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY),
        )
        page.layout(0, 0, width, height)
    }

    private suspend fun run(step: JSONObject): JSONObject {
        val page = view ?: return problem(CLOSED)
        val answer = suspendCancellableCoroutine<String> { waiting ->
            page.evaluateJavascript("$script($step)") { if (waiting.isActive) waiting.resume(it.orEmpty()) }
        }
        return try {
            JSONObject(answer)
        } catch (_: JSONException) {
            problem("The page cannot be read. Try again.")
        }
    }

    /** What the user would see of the page. */
    private suspend fun picture(page: WebView): JSONObject? {
        if (page.width <= 0 || page.height <= 0) return null
        val scale = minOf(1f, MAX_WIDTH / page.width, MAX_HEIGHT / page.height)
        val bitmap = Bitmap.createBitmap(
            (page.width * scale).toInt().coerceAtLeast(1),
            (page.height * scale).toInt().coerceAtLeast(1),
            Bitmap.Config.ARGB_8888,
        )
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        canvas.scale(scale, scale)
        canvas.translate(-page.scrollX.toFloat(), -page.scrollY.toFloat())
        page.draw(canvas)
        val data = withContext(Dispatchers.Default) {
            val bytes = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.JPEG, QUALITY, bytes)
            bitmap.recycle()
            Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP)
        }
        return JSONObject().put("mime", "image/jpeg").put("data", data)
    }

    /** Whether the page itself would leave the phone. What it loads, such as fonts, may come from elsewhere. */
    private fun leaves(request: WebResourceRequest) = request.isForMainFrame && !isLocal(request.url.toString())

    private inner class Client : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            if (!leaves(request)) return false
            val target = request.url.toString()
            note("Not opened, because it is not on localhost: $target")
            val isWebsite = request.url.scheme == "https" || request.url.scheme == "http"
            if (isWebsite && request.hasGesture() && working == null) refuse(target)
            return true
        }

        /** Forms do not ask above. Runs on another thread. */
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
            if (!leaves(request)) return null
            return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
        }

        override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
            // A server can still send the page elsewhere.
            if (!isLocal(url) && url != "about:blank") {
                view.stopLoading()
                view.loadUrl("about:blank")
                failure = "it leads to $url, which is not on localhost"
            }
            isLoading = true
        }

        override fun onPageFinished(view: WebView, url: String) {
            isLoading = false
            canGoBack = view.canGoBack()
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
            if (isLocal(url)) address = url
            canGoBack = view.canGoBack()
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (request.isForMainFrame) {
                failure = error.description.toString()
            } else {
                note("Not loaded: ${request.url} (${error.description})")
            }
        }

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
            // Browsers ask for the icon by themselves.
            if (request.url.path != "/favicon.ico") note("HTTP ${response.statusCode}: ${request.url}")
        }

        @SuppressLint("WebViewClientOnReceivedSslError")
        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
            handler.cancel()
            if (isLocal(error.url)) {
                failure = "its certificate is not trusted, use http instead"
                isLoading = false
            } else {
                note("Not loaded, the certificate is not trusted: ${error.url}")
            }
        }

        /** Without this, Android ends the app together with the page. */
        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
            if (view === this@WebPreview.view) {
                working?.cancel()
                drop()
                notices.show(Message(R.string.website_crashed))
            }
            return true
        }
    }

    private inner class Chrome : WebChromeClient() {
        override fun onConsoleMessage(message: ConsoleMessage): Boolean {
            val source = message.sourceId().orEmpty()
            val place = if (source.isEmpty()) "" else " ($source:${message.lineNumber()})"
            note("${message.messageLevel().name.lowercase()}: ${message.message()}$place")
            return true
        }

        override fun onJsAlert(view: WebView, url: String, message: String?, result: JsResult) =
            ask(PageDialog(message.orEmpty(), isQuestion = false, input = null, result))

        override fun onJsConfirm(view: WebView, url: String, message: String?, result: JsResult) =
            ask(PageDialog(message.orEmpty(), isQuestion = true, input = null, result))

        override fun onJsPrompt(
            view: WebView,
            url: String,
            message: String?,
            defaultValue: String?,
            result: JsPromptResult,
        ) = ask(PageDialog(message.orEmpty(), isQuestion = true, input = defaultValue.orEmpty(), result))

        /** Unsaved entries of a test page are not worth a question. */
        override fun onJsBeforeUnload(view: WebView, url: String, message: String?, result: JsResult): Boolean {
            result.confirm()
            return true
        }

        /** An agent cannot see the question, so it is accepted and told. */
        private fun ask(asked: PageDialog): Boolean {
            if (working != null) {
                note("The page asked, and it was accepted: ${asked.text}")
                asked.accept(asked.input.orEmpty())
            } else {
                answer(null)
                dialog = asked
            }
            return true
        }
    }

    private companion object {
        const val CLOSED = "The page is closed. Open it again."
        const val MAX_CONSOLE = 50
        const val SETTLE_MS = 400L
        const val LOAD_MS = 30_000L

        /** The agent gives up after a minute. */
        const val STEP_MS = 45_000L
        const val MAX_WIDTH = 800f
        const val MAX_HEIGHT = 1600f
        const val QUALITY = 80
    }
}
