package com.example.data.remote

import android.annotation.SuppressLint
import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import com.example.data.local.SessionStorage
import com.example.data.model.IgSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

data class BridgeHttpResponse(
    val statusCode: Int,
    val body: String,
    val error: String? = null,
)

data class DomActionResult(
    val success: Boolean,
    val isAlreadyInDesiredState: Boolean = false,
    val isPrivateRequested: Boolean = false,
    val verifiedByApi: Boolean = false,
    val isRateLimited: Boolean = false,
    val isChallenge: Boolean = false,
    val isNotFound: Boolean = false,
    val message: String = "",
)

class WebViewApiBridge(private val appContext: Context) {

    companion object {
        const val CHROME_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Safari/537.36"
        private const val ORIGIN_URL = "https://www.instagram.com/"
    }

    private val initMutex = Mutex()
    private val actionMutex = Mutex()
    private val pending = ConcurrentHashMap<String, CompletableDeferred<BridgeHttpResponse>>()

    @Volatile
    private var webView: WebView? = null

    @Volatile
    private var pageLoaded = false

    @Volatile
    private var readyDeferred: CompletableDeferred<Unit>? = null

    @Volatile
    private var latestWwwClaim: String = "0"

    private inner class JsBridge {
        @JavascriptInterface
        fun onFetchResult(requestId: String, jsonPayload: String) {
            val deferred = pending.remove(requestId) ?: return
            val parsed = runCatching {
                val obj = JSONObject(jsonPayload)
                val claim = obj.optString("claim", "")
                if (claim.isNotBlank() && claim != "null") {
                    latestWwwClaim = claim
                }
                BridgeHttpResponse(
                    statusCode = obj.optInt("status", 0),
                    body = obj.optString("body", ""),
                    error = obj.optString("error", "").takeIf { it.isNotBlank() },
                )
            }.getOrElse {
                BridgeHttpResponse(statusCode = 0, body = "", error = it.localizedMessage)
            }
            deferred.complete(parsed)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun getOrCreateAttachedWebView(context: Context): WebView {
        val wv = ensureWebViewInstance(context)
        (wv.parent as? ViewGroup)?.removeView(wv)
        return wv
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun ensureWebViewInstance(context: Context): WebView {
        webView?.let { return it }
        CookieManager.getInstance().setAcceptCookie(true)
        val wv = WebView(context).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            isFocusable = false
            isFocusableInTouchMode = false
            isClickable = false
            setOnTouchListener { _, _ -> false }
            visibility = View.VISIBLE
            setLayerType(View.LAYER_TYPE_NONE, null)

            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                useWideViewPort = true
                loadWithOverviewMode = true
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                userAgentString = CHROME_UA
            }
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            addJavascriptInterface(JsBridge(), "AndroidIgBridge")
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?,
                ): Boolean {
                    val u = request?.url?.toString().orEmpty()
                    return !u.startsWith("http://") && !u.startsWith("https://") ||
                        u.contains("applink.instagram.com", ignoreCase = true)
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    if (!url.isNullOrBlank() && url.contains("instagram.com")) {
                        pageLoaded = true
                        readyDeferred?.complete(Unit)
                    }
                }
            }
        }
        webView = wv
        return wv
    }

    private fun snapshotInstagramCookies(): Map<String, String> = runCatching {
        val raw = CookieManager.getInstance().getCookie(ORIGIN_URL).orEmpty()
        SessionStorage.parseCookieString(raw)
    }.getOrDefault(emptyMap())

    private fun normalizeCookieSessionId(raw: String): String {
        val trimmed = raw.trim().trim('"')
        if (trimmed.isBlank()) return ""
        return runCatching { URLDecoder.decode(trimmed, "UTF-8") }.getOrDefault(trimmed)
    }

    private suspend fun replaceCookiesInManager(cookies: Map<String, String>) {
        try {
            val manager = CookieManager.getInstance()
            withTimeout(2_500) {
                suspendCancellableCoroutine { cont ->
                    manager.removeSessionCookies {
                        manager.removeAllCookies {
                            if (cont.isActive) cont.resume(Unit)
                        }
                    }
                }
            }
            manager.setAcceptCookie(true)
            cookies.forEach { (k, v) ->
                val cleanKey = k.trim()
                val cleanVal = v.replace(";", "").replace("\r", "").replace("\n", "").trim()
                if (cleanKey.isNotBlank() && cleanVal.isNotBlank()) {
                    val cookieLine = "$cleanKey=$cleanVal; Path=/; Domain=.instagram.com; Secure"
                    manager.setCookie(ORIGIN_URL, cookieLine)
                    manager.setCookie("https://instagram.com/", cookieLine)
                    manager.setCookie("https://i.instagram.com/", cookieLine)
                }
            }
            manager.flush()
            delay(250)
            val expectedUid = cookies["ds_user_id"]?.trim().orEmpty()
            val expectedSid = normalizeCookieSessionId(cookies["sessionid"].orEmpty())
            val snap = snapshotInstagramCookies()
            val appliedUid = snap["ds_user_id"]?.trim().orEmpty()
            val appliedSid = normalizeCookieSessionId(snap["sessionid"].orEmpty())
            if ((expectedUid.isNotBlank() && appliedUid != expectedUid) ||
                (expectedSid.isNotBlank() && appliedSid != expectedSid)
            ) {
                cookies.forEach { (k, v) ->
                    val cleanKey = k.trim()
                    val cleanVal = v.replace(";", "").replace("\r", "").replace("\n", "").trim()
                    if (cleanKey.isNotBlank() && cleanVal.isNotBlank()) {
                        val cookieLine = "$cleanKey=$cleanVal; Path=/; Domain=.instagram.com; Secure"
                        manager.setCookie(ORIGIN_URL, cookieLine)
                        manager.setCookie("https://instagram.com/", cookieLine)
                        manager.setCookie("https://i.instagram.com/", cookieLine)
                    }
                }
                manager.flush()
                delay(220)
            }
        } catch (c: CancellationException) {
            if (c !is TimeoutCancellationException) throw c
        } catch (_: Throwable) {
        }
    }

    private fun sessionCookieMap(session: IgSession): Map<String, String> {
        val parsed = SessionStorage.parseCookieString(session.cookiesRaw).toMutableMap()
        if (session.sessionId.isNotBlank()) parsed["sessionid"] = session.sessionId
        if (session.userId.isNotBlank()) parsed["ds_user_id"] = session.userId
        if (session.csrfToken.isNotBlank()) parsed["csrftoken"] = session.csrfToken
        return parsed
    }

    private fun ensureSessionCookiesInManager(session: IgSession?) {
        if (session == null) return
        runCatching {
            val manager = CookieManager.getInstance()
            manager.setAcceptCookie(true)
            val existing = manager.getCookie(ORIGIN_URL).orEmpty()
            val existingMap = SessionStorage.parseCookieString(existing)
            if (session.sessionId.isNotBlank() &&
                normalizeCookieSessionId(existingMap["sessionid"].orEmpty()) != normalizeCookieSessionId(session.sessionId)
            ) {
                sessionCookieMap(session).forEach { (k, v) ->
                    manager.setCookie(ORIGIN_URL, "$k=$v; Path=/; Domain=.instagram.com")
                }
                manager.flush()
            }
        }
    }

    private fun readLiveCsrfToken(fallback: String): String {
        val live = runCatching {
            val raw = CookieManager.getInstance().getCookie(ORIGIN_URL).orEmpty()
            SessionStorage.parseCookieString(raw)["csrftoken"]
        }.getOrNull()
        return live?.takeIf { it.isNotBlank() } ?: fallback
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun ensureInitialized(session: IgSession?) {
        ensureSessionCookiesInManager(session)
        if (webView != null && pageLoaded) return

        initMutex.withLock {
            if (webView != null && pageLoaded) return@withLock

            val deferred = CompletableDeferred<Unit>()
            readyDeferred = deferred

            withContext(Dispatchers.Main) {
                val wv = ensureWebViewInstance(appContext)
                val currentUrl = wv.url.orEmpty()
                if (!currentUrl.contains("instagram.com")) {
                    wv.loadUrl(ORIGIN_URL)
                } else {
                    pageLoaded = true
                    deferred.complete(Unit)
                }
            }

            try {
                withTimeout(15_000) {
                    deferred.await()
                }
            } catch (_: TimeoutCancellationException) {
            }
            pageLoaded = true
        }
    }

    /**
     * Temporarily loads [session] cookies + [targetUrl] into the hidden Chromium WebView,
     * runs [block], and restores the original user's cookies afterward so the active session
     * is never lost when executing multi-account pool actions.
     */
    private suspend fun <T> withTemporarySessionPage(
        session: IgSession,
        targetUrl: String,
        forceReloadSameSession: Boolean = false,
        block: suspend (WebView) -> T,
    ): T {
        val previousCookies = snapshotInstagramCookies()
        val prevSessionId = previousCookies["sessionid"].orEmpty()
        val switchingUser = session.sessionId.isNotBlank() &&
            normalizeCookieSessionId(prevSessionId) != normalizeCookieSessionId(session.sessionId)

        val wv = withContext(Dispatchers.Main) {
            ensureWebViewInstance(appContext)
        }

        if (switchingUser) {
            latestWwwClaim = "0"
            pageLoaded = false
            withContext(Dispatchers.Main) {
                wv.stopLoading()
                if (wv.url.orEmpty().contains("instagram.com", ignoreCase = true)) {
                    wv.evaluateJavascript(
                        "try{sessionStorage.clear();localStorage.clear();}catch(_){}",
                        null,
                    )
                }
                runCatching { WebStorage.getInstance().deleteAllData() }
                runCatching { wv.clearCache(false) }
                wv.clearHistory()
                wv.clearFormData()
                wv.loadUrl("about:blank")
            }
            delay(100)
            replaceCookiesInManager(sessionCookieMap(session))
        }

        return try {
            val currentUrl = withContext(Dispatchers.Main) { wv.url.orEmpty() }
            val needsNavigation = switchingUser ||
                forceReloadSameSession ||
                !pageLoaded ||
                !currentUrl.startsWith(targetUrl.substringBefore("?"), ignoreCase = true)

            if (needsNavigation) {
                val loadDeferred = CompletableDeferred<Unit>()
                readyDeferred = loadDeferred
                withContext(Dispatchers.Main) {
                    wv.loadUrl(targetUrl)
                }
                try {
                    withTimeout(14_000) {
                        loadDeferred.await()
                    }
                } catch (_: TimeoutCancellationException) {
                }
                pageLoaded = true
                delay(750)
            }

            block(wv)
        } finally {
            if (switchingUser) {
                latestWwwClaim = "0"
                pageLoaded = false
                withContext(Dispatchers.Main) {
                    wv.stopLoading()
                    if (wv.url.orEmpty().contains("instagram.com", ignoreCase = true)) {
                        wv.evaluateJavascript(
                            "try{sessionStorage.clear();localStorage.clear();}catch(_){}",
                            null,
                        )
                    }
                    runCatching { WebStorage.getInstance().deleteAllData() }
                    runCatching { wv.clearCache(false) }
                    wv.clearHistory()
                    wv.clearFormData()
                    wv.loadUrl("about:blank")
                }
                delay(80)
                if (prevSessionId.isNotBlank()) {
                    replaceCookiesInManager(previousCookies)
                } else {
                    replaceCookiesInManager(emptyMap())
                }
            }
        }
    }

    suspend fun reset() {
        initMutex.withLock {
            pageLoaded = false
            latestWwwClaim = "0"
            withContext(Dispatchers.Main) {
                webView?.loadUrl("about:blank")
            }
        }
    }

    suspend fun clearAllCookies() {
        initMutex.withLock {
            pageLoaded = false
            latestWwwClaim = "0"
            withContext(Dispatchers.Main) {
                runCatching { WebStorage.getInstance().deleteAllData() }
                webView?.let { wv ->
                    wv.stopLoading()
                    wv.clearHistory()
                    wv.clearFormData()
                    wv.evaluateJavascript("try{localStorage.clear();sessionStorage.clear();}catch(_){}", null)
                    wv.loadUrl("about:blank")
                }
            }
        }
        try {
            val manager = CookieManager.getInstance()
            withTimeout(3_000) {
                suspendCancellableCoroutine { cont ->
                    manager.removeSessionCookies {
                        manager.removeAllCookies {
                            if (cont.isActive) cont.resume(Unit)
                        }
                    }
                }
            }
            manager.flush()
            delay(120)
        } catch (c: CancellationException) {
            if (c !is TimeoutCancellationException) throw c
        } catch (_: Throwable) {
        }
    }

    suspend fun request(
        url: String,
        method: String = "GET",
        formParams: Map<String, String> = emptyMap(),
        csrfFallback: String = "",
        session: IgSession? = null,
        isXhr: Boolean = true,
    ): BridgeHttpResponse = actionMutex.withLock {
        ensureInitialized(session)
        val wv = webView ?: return@withLock BridgeHttpResponse(0, "", "WebView tayyor emas")
        executeFetchInsideWebView(wv, url, method, formParams, csrfFallback, isXhr)
    }

    suspend fun requestWithSessionContext(
        url: String,
        method: String = "POST",
        formParams: Map<String, String> = emptyMap(),
        session: IgSession,
        pageContextUrl: String = ORIGIN_URL,
    ): BridgeHttpResponse = actionMutex.withLock {
        withTemporarySessionPage(session, pageContextUrl) { wv ->
            executeFetchInsideWebView(
                wv = wv,
                url = url,
                method = method,
                formParams = formParams,
                csrfFallback = session.csrfToken,
                isXhr = true,
            )
        }
    }

    suspend fun performCommentAction(
        mediaId: String,
        shortCode: String,
        commentText: String,
        session: IgSession,
    ): BridgeHttpResponse = actionMutex.withLock {
        val pageUrl = if (shortCode.isNotBlank()) "${ORIGIN_URL}p/$shortCode/" else ORIGIN_URL
        withTemporarySessionPage(
            session = session,
            targetUrl = pageUrl,
            forceReloadSameSession = false,
        ) { wv ->
            // Wait slightly for React / Polaris state & media metadata hydration
            var resolvedMediaId = mediaId
            for (attempt in 0 until 8) {
                val extractedId = evaluateString(wv, EXTRACT_PAGE_MEDIA_ID_JS)
                if (extractedId == "LOGIN" || extractedId == "CHALLENGE") {
                    return@withTemporarySessionPage BridgeHttpResponse(
                        statusCode = 403,
                        body = "{\"require_login\":true,\"message\":\"Instagram sessiyani tasdiqlashni so'ramoqda\"}",
                    )
                }
                if (extractedId.isNotBlank() && extractedId.all { it.isDigit() }) {
                    resolvedMediaId = extractedId
                    break
                }
                delay(350)
            }

            // 1. Try real Chromium XHR inside the post page context (/api/v1/web/comments/{id}/add/)
            val webAddResp = executeFetchInsideWebView(
                wv = wv,
                url = "${ORIGIN_URL}api/v1/web/comments/$resolvedMediaId/add/",
                method = "POST",
                formParams = mapOf("comment_text" to commentText),
                csrfFallback = session.csrfToken,
                isXhr = true,
            )
            val webAddJson = runCatching { JSONObject(webAddResp.body.trimStart().removePrefix("for (;;);").trimStart()) }.getOrNull()
            if (webAddResp.statusCode in 200..299 && webAddJson != null && !webAddJson.optString("status").equals("fail", true)) {
                return@withTemporarySessionPage webAddResp
            }
            if (webAddResp.statusCode == 429 || webAddJson?.optBoolean("require_login", false) == true) {
                return@withTemporarySessionPage webAddResp
            }

            // 2. Try Instagram v1 media comment XHR inside Chromium WebView (/api/v1/media/{id}/comment/)
            val v1CommentResp = executeFetchInsideWebView(
                wv = wv,
                url = "${ORIGIN_URL}api/v1/media/$resolvedMediaId/comment/",
                method = "POST",
                formParams = mapOf(
                    "comment_text" to commentText,
                    "idempotence_token" to UUID.randomUUID().toString(),
                    "container_module" to "comments_v2_feed_timeline",
                ),
                csrfFallback = session.csrfToken,
                isXhr = true,
            )
            val v1Json = runCatching { JSONObject(v1CommentResp.body.trimStart().removePrefix("for (;;);").trimStart()) }.getOrNull()
            if (v1CommentResp.statusCode in 200..299 && v1Json != null && !v1Json.optString("status").equals("fail", true)) {
                return@withTemporarySessionPage v1CommentResp
            }
            if (v1CommentResp.statusCode == 429 || v1Json?.optBoolean("require_login", false) == true) {
                return@withTemporarySessionPage v1CommentResp
            }

            val bestXhrResp = if (v1CommentResp.statusCode != 404 && v1CommentResp.statusCode != 0) {
                v1CommentResp
            } else {
                webAddResp
            }

            // 3. Fallback to real WebView DOM comment submission on the post page
            if (shortCode.isBlank()) {
                return@withTemporarySessionPage bestXhrResp
            }

            var hasBox = evaluateString(wv, CHECK_COMMENT_INPUT_JS)
            if (hasBox == "NONE") {
                evaluateString(wv, CLICK_OPEN_COMMENT_ICON_JS)
                for (i in 0 until 8) {
                    delay(350)
                    hasBox = evaluateString(wv, CHECK_COMMENT_INPUT_JS)
                    if (hasBox == "READY" || hasBox == "LOGIN" || hasBox == "CHALLENGE") break
                }
            }
            if (hasBox == "LOGIN" || hasBox == "CHALLENGE") {
                return@withTemporarySessionPage BridgeHttpResponse(
                    statusCode = 403,
                    body = "{\"require_login\":true,\"message\":\"Instagram sessiyani tasdiqlashni so'ramoqda\"}",
                )
            }
            if (hasBox != "READY") {
                return@withTemporarySessionPage bestXhrResp
            }

            val setResult = evaluateString(wv, buildSetAndSubmitCommentJs(commentText))
            if (setResult != "SUBMITTED") {
                return@withTemporarySessionPage bestXhrResp
            }

            for (i in 0 until 14) {
                delay(350)
                val poll = evaluateString(wv, POLL_COMMENT_SUBMITTED_JS)
                when (poll) {
                    "POSTED" -> return@withTemporarySessionPage BridgeHttpResponse(
                        statusCode = 200,
                        body = "{\"status\":\"ok\",\"via\":\"dom\"}",
                    )
                    "RATE_LIMIT" -> return@withTemporarySessionPage BridgeHttpResponse(
                        statusCode = 429,
                        body = "{\"status\":\"fail\",\"message\":\"Instagram vaqtinchalik cheklov qo'ydi. Biroz kuting.\"}",
                    )
                    "LOGIN", "CHALLENGE" -> return@withTemporarySessionPage BridgeHttpResponse(
                        statusCode = 403,
                        body = "{\"require_login\":true,\"message\":\"Instagram tasdiqlash so'ramoqda.\"}",
                    )
                }
            }
            bestXhrResp
        }
    }

    suspend fun performMediaLikeAction(
        mediaId: String,
        shortCode: String,
        like: Boolean,
        session: IgSession,
    ): BridgeHttpResponse = actionMutex.withLock {
        val candidateUrls = if (shortCode.isNotBlank()) {
            listOf("${ORIGIN_URL}reel/$shortCode/", "${ORIGIN_URL}p/$shortCode/")
        } else {
            listOf(ORIGIN_URL)
        }

        var lastResponse: BridgeHttpResponse = BridgeHttpResponse(
            statusCode = 400,
            body = "{\"status\":\"fail\",\"message\":\"Instagram like amalini tasdiqlamadi\"}",
        )

        for ((urlIdx, pageUrl) in candidateUrls.withIndex()) {
            val result = withTemporarySessionPage(
                session = session,
                targetUrl = pageUrl,
                forceReloadSameSession = shortCode.isNotBlank(),
            ) { wv ->
                val stateCheckJs = buildCheckMediaPageStateJs(like, session.userId)
                var pageState = "LOADING"
                var resolvedMediaId = mediaId

                for (attempt in 0 until 16) {
                    val extractedId = evaluateString(wv, EXTRACT_PAGE_MEDIA_ID_JS)
                    if (extractedId == "LOGIN" || extractedId == "CHALLENGE") {
                        return@withTemporarySessionPage BridgeHttpResponse(
                            statusCode = 403,
                            body = "{\"require_login\":true,\"message\":\"Instagram sessiyani tasdiqlashni so'ramoqda\"}",
                        )
                    }
                    if (extractedId.isNotBlank() && extractedId.all { it.isDigit() }) {
                        resolvedMediaId = extractedId
                    }
                    pageState = evaluateString(wv, stateCheckJs)
                    when (pageState) {
                        "COOKIE_MISMATCH" -> return@withTemporarySessionPage BridgeHttpResponse(
                            statusCode = 400,
                            body = "{\"status\":\"fail\",\"message\":\"Sessiya almashtirishda mos kelmaslik yuz berdi\"}",
                        )
                        "LOGIN", "CHALLENGE" -> return@withTemporarySessionPage BridgeHttpResponse(
                            statusCode = 403,
                            body = "{\"require_login\":true,\"message\":\"Instagram sessiyani tasdiqlashni so'ramoqda\"}",
                        )
                        "RATE_LIMIT" -> return@withTemporarySessionPage BridgeHttpResponse(
                            statusCode = 429,
                            body = "{\"status\":\"fail\",\"message\":\"Instagram vaqtinchalik cheklov qo'ydi.\"}",
                        )
                        "NOT_FOUND" -> return@withTemporarySessionPage BridgeHttpResponse(
                            statusCode = 404,
                            body = "{\"status\":\"fail\",\"message\":\"Video sahifasi topilmadi\"}",
                        )
                        "READY", "ALREADY" -> break
                    }
                    delay(350)
                }

                if (pageState == "ALREADY") {
                    return@withTemporarySessionPage BridgeHttpResponse(
                        statusCode = 200,
                        body = "{\"status\":\"ok\",\"already\":true,\"via\":\"dom\"}",
                    )
                }

                // 1. Try real Chromium XHR inside the loaded media page context
                val endpoint = if (like) "like" else "unlike"
                val xhrUrls = listOf(
                    "${ORIGIN_URL}api/v1/web/likes/$resolvedMediaId/$endpoint/",
                    "${ORIGIN_URL}api/v1/media/$resolvedMediaId/$endpoint/",
                )
                var lastXhrResp = BridgeHttpResponse(statusCode = 0, body = "")
                for (xhrUrl in xhrUrls) {
                    val xhrResp = executeFetchInsideWebView(
                        wv = wv,
                        url = xhrUrl,
                        method = "POST",
                        formParams = emptyMap(),
                        csrfFallback = session.csrfToken,
                        isXhr = true,
                    )
                    if (xhrResp.statusCode != 404 && xhrResp.statusCode != 0) {
                        lastXhrResp = xhrResp
                    } else if (lastXhrResp.statusCode == 0) {
                        lastXhrResp = xhrResp
                    }
                    val xhrJson = runCatching {
                        JSONObject(xhrResp.body.trimStart().removePrefix("for (;;);").trimStart())
                    }.getOrNull()
                    if (xhrResp.statusCode in 200..299 &&
                        xhrJson != null &&
                        xhrJson.optString("status").equals("ok", ignoreCase = true) &&
                        !xhrJson.optBoolean("spam", false)
                    ) {
                        return@withTemporarySessionPage BridgeHttpResponse(
                            statusCode = 200,
                            body = "{\"status\":\"ok\",\"via\":\"xhr\"}",
                        )
                    }
                    if (xhrResp.statusCode == 429) {
                        return@withTemporarySessionPage xhrResp
                    }
                    if (xhrJson?.optBoolean("require_login", false) == true || xhrResp.statusCode == 401) {
                        return@withTemporarySessionPage xhrResp
                    }
                }

                // 2. Real DOM click fallback (even if initial poll returned LOADING, attempt live click & scroll)
                if (shortCode.isNotBlank() && pageState != "NOT_FOUND") {
                    var domClick = evaluateString(wv, buildClickLikeButtonJs(like))
                    if (domClick == "NONE") {
                        withContext(Dispatchers.Main) {
                            wv.evaluateJavascript("try{window.scrollBy(0, 140);}catch(_){}", null)
                        }
                        delay(500)
                        domClick = evaluateString(wv, buildClickLikeButtonJs(like))
                    }
                    if (domClick == "ALREADY") {
                        return@withTemporarySessionPage BridgeHttpResponse(
                            statusCode = 200,
                            body = "{\"status\":\"ok\",\"already\":true,\"via\":\"dom\"}",
                        )
                    }
                    if (domClick == "CLICKED") {
                        var domConfirmed = false
                        for (attempt in 0 until 14) {
                            delay(350)
                            val nextState = evaluateString(wv, stateCheckJs)
                            when (nextState) {
                                "ALREADY" -> {
                                    domConfirmed = true
                                    break
                                }
                                "LOGIN", "CHALLENGE" -> return@withTemporarySessionPage BridgeHttpResponse(
                                    statusCode = 403,
                                    body = "{\"require_login\":true,\"message\":\"Instagram sessiyani tasdiqlashni so'ramoqda\"}",
                                )
                                "RATE_LIMIT" -> return@withTemporarySessionPage BridgeHttpResponse(
                                    statusCode = 429,
                                    body = "{\"status\":\"fail\",\"message\":\"Instagram vaqtinchalik cheklov qo'ydi.\"}",
                                )
                            }
                        }
                        if (domConfirmed) {
                            val verifyResp = executeFetchInsideWebView(
                                wv = wv,
                                url = "${ORIGIN_URL}api/v1/media/$resolvedMediaId/info/",
                                method = "GET",
                                formParams = emptyMap(),
                                csrfFallback = session.csrfToken,
                                isXhr = true,
                            )
                            val verifyJson = runCatching {
                                JSONObject(verifyResp.body.trimStart().removePrefix("for (;;);").trimStart())
                            }.getOrNull()
                            val item = verifyJson?.optJSONArray("items")?.optJSONObject(0)
                            if (item != null && item.has("has_liked")) {
                                val hasLikedNow = item.optBoolean("has_liked", false)
                                if (hasLikedNow != like) {
                                    return@withTemporarySessionPage BridgeHttpResponse(
                                        statusCode = 400,
                                        body = "{\"status\":\"fail\",\"message\":\"Instagram like amalini tasdiqlamadi\"}",
                                    )
                                }
                                return@withTemporarySessionPage BridgeHttpResponse(
                                    statusCode = 200,
                                    body = "{\"status\":\"ok\",\"via\":\"dom_verified\"}",
                                )
                            }
                            return@withTemporarySessionPage BridgeHttpResponse(
                                statusCode = 200,
                                body = "{\"status\":\"ok\",\"via\":\"dom\"}",
                            )
                        }
                    }
                }

                if (lastXhrResp.statusCode in 200..299 && lastXhrResp.body.isNotBlank()) {
                    return@withTemporarySessionPage BridgeHttpResponse(
                        statusCode = 400,
                        body = "{\"status\":\"fail\",\"message\":\"Instagram like amalini tasdiqlamadi\"}",
                    )
                }
                if (lastXhrResp.statusCode != 0) lastXhrResp else BridgeHttpResponse(
                    statusCode = 400,
                    body = "{\"status\":\"fail\",\"message\":\"Video sahifasida like tugmasi topilmadi\"}",
                )
            }

            lastResponse = result
            val shouldRetryNextUrl = result.statusCode == 404 && urlIdx < candidateUrls.lastIndex
            if (!shouldRetryNextUrl) {
                return@withLock result
            }
        }
        lastResponse
    }

    private suspend fun executeFetchInsideWebView(
        wv: WebView,
        url: String,
        method: String,
        formParams: Map<String, String>,
        csrfFallback: String,
        isXhr: Boolean,
    ): BridgeHttpResponse {
        val liveCsrf = readLiveCsrfToken(csrfFallback)
        val requestId = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<BridgeHttpResponse>()
        pending[requestId] = deferred

        val encodedBody = if (method.equals("POST", ignoreCase = true) && formParams.isNotEmpty()) {
            formParams.entries.joinToString("&") { (k, v) ->
                "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
            }
        } else {
            ""
        }

        val headersJson = if (isXhr) {
            """
            {
              'accept': '*/*',
              'x-ig-app-id': '936619743392459',
              'x-asbd-id': '129477',
              'x-requested-with': 'XMLHttpRequest',
              'x-ig-www-claim': claimVal,
              'x-csrftoken': csrf
            }
            """.trimIndent()
        } else {
            """
            {
              'accept': 'text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8'
            }
            """.trimIndent()
        }

        val js = """
            (async function() {
              try {
                var m = document.cookie.match(/(?:^|;\s*)csrftoken=([^;]+)/);
                var docCsrf = m ? decodeURIComponent(m[1]) : '';
                var csrf = docCsrf || ${JSONObject.quote(liveCsrf)};
                if (!csrf && document.documentElement) {
                  var hm = document.documentElement.innerHTML.match(/"csrf_token"\s*:\s*"([^"]+)"/);
                  if (hm) csrf = hm[1];
                }
                var claimVal = ${JSONObject.quote(latestWwwClaim)};
                if (!claimVal || claimVal === '0') {
                  try {
                    claimVal = sessionStorage.getItem('www-claim-v2') || localStorage.getItem('www-claim-v2') || '0';
                  } catch(_) { claimVal = '0'; }
                }
                var opts = {
                  method: ${JSONObject.quote(method.uppercase())},
                  credentials: 'include',
                  cache: 'no-store',
                  headers: $headersJson
                };
                if (${if (isXhr) "true" else "false"} && document.documentElement) {
                  var rh = document.documentElement.innerHTML.match(/"rollout_hash"\s*:\s*"([^"]+)"/);
                  if (rh && rh[1]) opts.headers['x-instagram-ajax'] = rh[1];
                }
                if (${JSONObject.quote(method.uppercase())} === 'POST') {
                  opts.headers['content-type'] = 'application/x-www-form-urlencoded';
                  opts.body = ${JSONObject.quote(encodedBody)};
                }
                var res = await fetch(${JSONObject.quote(url)}, opts);
                var newClaim = res.headers ? (res.headers.get('x-ig-set-www-claim') || '') : '';
                var txt = await res.text();
                AndroidIgBridge.onFetchResult(${JSONObject.quote(requestId)}, JSON.stringify({
                  status: res.status,
                  claim: newClaim,
                  body: txt
                }));
              } catch (e) {
                AndroidIgBridge.onFetchResult(${JSONObject.quote(requestId)}, JSON.stringify({
                  status: 0,
                  claim: '',
                  body: '',
                  error: String(e)
                }));
              }
            })();
        """.trimIndent()

        withContext(Dispatchers.Main) {
            wv.evaluateJavascript(js, null)
        }

        return try {
            withTimeout(25_000) {
                deferred.await()
            }
        } catch (_: TimeoutCancellationException) {
            pending.remove(requestId)
            BridgeHttpResponse(0, "", "So'rov vaqti tugadi")
        } catch (c: CancellationException) {
            pending.remove(requestId)
            throw c
        } catch (e: Exception) {
            pending.remove(requestId)
            BridgeHttpResponse(0, "", e.localizedMessage ?: "So'rov bajarilmadi")
        }
    }

    suspend fun performFollowViaBridge(
        targetUserId: String,
        username: String,
        session: IgSession,
    ): DomActionResult = actionMutex.withLock {
        val clean = username.trim().removePrefix("@")
        val pageUrl = if (clean.isNotBlank()) "https://www.instagram.com/$clean/" else ORIGIN_URL
        withTemporarySessionPage(
            session = session,
            targetUrl = pageUrl,
            forceReloadSameSession = true,
        ) { wv ->
            val checkScript = buildCheckProfileStateJs(clean, session.userId)
            var currentState = "LOADING"
            if (clean.isNotBlank()) {
                for (attempt in 0 until 20) {
                    currentState = evaluateString(wv, checkScript)
                    if (currentState != "LOADING") break
                    delay(350)
                }
                when (currentState) {
                    "COOKIE_MISMATCH" -> {
                        return@withTemporarySessionPage DomActionResult(
                            success = false,
                            message = "Sessiya almashtirishda mos kelmaslik yuz berdi",
                        )
                    }
                    "LOGIN", "CHALLENGE" -> {
                        return@withTemporarySessionPage DomActionResult(
                            success = false,
                            isChallenge = true,
                            message = "Instagram sessiyani tasdiqlashni so'ramoqda. Brauzerda tasdiqlang.",
                        )
                    }
                    "NOT_FOUND" -> {
                        return@withTemporarySessionPage DomActionResult(
                            success = false,
                            isNotFound = true,
                            message = "@$clean profili topilmadi",
                        )
                    }
                    "RATE_LIMIT" -> {
                        return@withTemporarySessionPage DomActionResult(
                            success = false,
                            isRateLimited = true,
                            message = "Instagram vaqtinchalik cheklov qo'ydi. Biroz kuting.",
                        )
                    }
                    "FOLLOWING", "REQUESTED" -> {
                        return@withTemporarySessionPage DomActionResult(
                            success = true,
                            isAlreadyInDesiredState = true,
                            isPrivateRequested = currentState == "REQUESTED",
                        )
                    }
                }
            }

            // 1. Try Chromium XHR inside this already-loaded profile context first
            val xhrEndpoints = listOf(
                "${ORIGIN_URL}api/v1/friendships/create/$targetUserId/" to mapOf(
                    "container_module" to "profile",
                    "user_id" to targetUserId,
                ),
                "${ORIGIN_URL}api/v1/web/friendships/$targetUserId/follow/" to mapOf(
                    "container_module" to "profile",
                ),
            )
            var lastXhrErr: DomActionResult? = null
            for ((url, params) in xhrEndpoints) {
                val resp = executeFetchInsideWebView(
                    wv = wv,
                    url = url,
                    method = "POST",
                    formParams = params,
                    csrfFallback = session.csrfToken,
                    isXhr = true,
                )
                val parsed = parseBridgeFollowJson(resp)
                if (parsed != null) return@withTemporarySessionPage parsed
                if (resp.statusCode == 429) {
                    return@withTemporarySessionPage DomActionResult(
                        success = false,
                        isRateLimited = true,
                        message = "Instagram so'rovlar limitiga yetdi (429). Biroz kuting.",
                    )
                }
                if (resp.statusCode == 401 || resp.statusCode == 403) {
                    val bodyLower = resp.body.lowercase()
                    if (!bodyLower.contains("csrf")) {
                        lastXhrErr = DomActionResult(
                            success = false,
                            isChallenge = true,
                            message = "Instagram sessiyani tasdiqlashni so'ramoqda. Qayta ulaning.",
                        )
                    }
                }
            }

            // 2. Real DOM click on the Follow button on the ALREADY-loaded profile page
            if (clean.isNotBlank() &&
                currentState != "LOGIN" &&
                currentState != "CHALLENGE" &&
                currentState != "NOT_FOUND" &&
                currentState != "RATE_LIMIT" &&
                currentState != "COOKIE_MISMATCH"
            ) {
                var clicked = evaluateString(wv, CLICK_FOLLOW_JS)
                if (clicked == "NONE") {
                    delay(450)
                    clicked = evaluateString(wv, CLICK_FOLLOW_JS)
                }
                if (clicked == "CLICKED") {
                    for (attempt in 0 until 14) {
                        delay(350)
                        val next = evaluateString(wv, checkScript)
                        if (next == "FOLLOWING" || next == "REQUESTED") {
                            // Cross-verify inside this authenticated WebView context
                            val verifyResp = executeFetchInsideWebView(
                                wv = wv,
                                url = "${ORIGIN_URL}api/v1/friendships/show/$targetUserId/",
                                method = "GET",
                                formParams = emptyMap(),
                                csrfFallback = session.csrfToken,
                                isXhr = true,
                            )
                            val verifyJson = runCatching {
                                JSONObject(verifyResp.body.trimStart().removePrefix("for (;;);").trimStart())
                            }.getOrNull()
                            if (verifyResp.statusCode in 200..299 && verifyJson != null && verifyJson.has("following")) {
                                val apiFollowing = verifyJson.optBoolean("following", false)
                                val apiRequested = verifyJson.optBoolean("outgoing_request", false)
                                if (!apiFollowing && !apiRequested) {
                                    return@withTemporarySessionPage DomActionResult(
                                        success = false,
                                        message = "Instagram obunani tasdiqlamadi",
                                    )
                                }
                                return@withTemporarySessionPage DomActionResult(
                                    success = true,
                                    isPrivateRequested = apiRequested && !apiFollowing,
                                    verifiedByApi = true,
                                )
                            }
                            return@withTemporarySessionPage DomActionResult(
                                success = true,
                                isPrivateRequested = next == "REQUESTED",
                                verifiedByApi = false,
                            )
                        }
                        if (next == "RATE_LIMIT") {
                            return@withTemporarySessionPage DomActionResult(
                                success = false,
                                isRateLimited = true,
                                message = "Instagram vaqtinchalik cheklov qo'ydi. Biroz kuting.",
                            )
                        }
                        if (next == "CHALLENGE" || next == "LOGIN") {
                            return@withTemporarySessionPage DomActionResult(
                                success = false,
                                isChallenge = true,
                                message = "Instagram tasdiqlash so'ramoqda.",
                            )
                        }
                    }
                }
            }

            lastXhrErr ?: DomActionResult(
                success = false,
                message = if (clean.isNotBlank() && currentState == "LOADING") {
                    "@$clean sahifasi yuklanmadi"
                } else {
                    "Instagram obunani tasdiqlamadi"
                },
            )
        }
    }

    private fun parseBridgeFollowJson(resp: BridgeHttpResponse): DomActionResult? {
        if (resp.statusCode !in 200..299) return null
        val cleaned = resp.body.trimStart().removePrefix("for (;;);").trimStart()
        val json = runCatching { JSONObject(cleaned) }.getOrNull() ?: return null
        if (json.optString("status").equals("fail", true) || json.optBoolean("spam", false)) {
            return null
        }
        val statusObj = json.optJSONObject("friendship_status")
        if (statusObj != null) {
            val following = statusObj.optBoolean("following", false)
            val outgoing = statusObj.optBoolean("outgoing_request", false)
            if (following || outgoing) {
                return DomActionResult(
                    success = true,
                    isPrivateRequested = outgoing && !following,
                    verifiedByApi = true,
                )
            }
            return null
        }
        val resultStr = json.optString("result", "")
        if (resultStr.equals("following", true) || resultStr.equals("requested", true)) {
            return DomActionResult(
                success = true,
                isPrivateRequested = resultStr.equals("requested", true),
                verifiedByApi = true,
            )
        }
        return null
    }

    suspend fun performProfileAction(
        username: String,
        follow: Boolean,
        session: IgSession,
    ): DomActionResult = actionMutex.withLock {
        val clean = username.trim().removePrefix("@")
        if (clean.isBlank()) {
            return@withLock DomActionResult(success = false, message = "Username bo'sh")
        }

        val profileUrl = "https://www.instagram.com/$clean/"
        withTemporarySessionPage(
            session = session,
            targetUrl = profileUrl,
            forceReloadSameSession = true,
        ) { wv ->
            val checkScript = buildCheckProfileStateJs(clean, session.userId)
            var currentState = "LOADING"
            for (attempt in 0 until 20) {
                currentState = evaluateString(wv, checkScript)
                if (currentState != "LOADING") break
                delay(350)
            }

            when (currentState) {
                "COOKIE_MISMATCH" -> {
                    return@withTemporarySessionPage DomActionResult(
                        success = false,
                        message = "Sessiya almashtirishda mos kelmaslik yuz berdi",
                    )
                }
                "LOGIN", "CHALLENGE" -> {
                    return@withTemporarySessionPage DomActionResult(
                        success = false,
                        isChallenge = true,
                        message = "Instagram sessiyani tasdiqlashni so'ramoqda. Brauzerda tasdiqlang.",
                    )
                }
                "NOT_FOUND" -> {
                    return@withTemporarySessionPage DomActionResult(
                        success = false,
                        isNotFound = true,
                        message = "@$clean profili topilmadi",
                    )
                }
                "RATE_LIMIT" -> {
                    return@withTemporarySessionPage DomActionResult(
                        success = false,
                        isRateLimited = true,
                        message = "Instagram vaqtinchalik cheklov qo'ydi. Biroz kuting.",
                    )
                }
                "LOADING" -> {
                    return@withTemporarySessionPage DomActionResult(
                        success = false,
                        message = "@$clean sahifasi yuklanmadi",
                    )
                }
            }

            if (follow) {
                if (currentState == "FOLLOWING" || currentState == "REQUESTED") {
                    return@withTemporarySessionPage DomActionResult(
                        success = true,
                        isAlreadyInDesiredState = true,
                        isPrivateRequested = currentState == "REQUESTED",
                    )
                }
                if (currentState != "FOLLOW") {
                    return@withTemporarySessionPage DomActionResult(
                        success = false,
                        message = "Obuna tugmasi topilmadi ($currentState)",
                    )
                }

                val clicked = evaluateString(wv, CLICK_FOLLOW_JS)
                if (clicked != "CLICKED") {
                    return@withTemporarySessionPage DomActionResult(success = false, message = "Obuna tugmasini bosib bo'lmadi")
                }

                for (attempt in 0 until 14) {
                    delay(350)
                    val next = evaluateString(wv, checkScript)
                    if (next == "FOLLOWING" || next == "REQUESTED") {
                        return@withTemporarySessionPage DomActionResult(
                            success = true,
                            isPrivateRequested = next == "REQUESTED",
                        )
                    }
                    if (next == "RATE_LIMIT") {
                        return@withTemporarySessionPage DomActionResult(
                            success = false,
                            isRateLimited = true,
                            message = "Instagram vaqtinchalik cheklov qo'ydi. Biroz kuting.",
                        )
                    }
                    if (next == "CHALLENGE" || next == "LOGIN") {
                        return@withTemporarySessionPage DomActionResult(
                            success = false,
                            isChallenge = true,
                            message = "Instagram tasdiqlash so'ramoqda.",
                        )
                    }
                }
                return@withTemporarySessionPage DomActionResult(
                    success = false,
                    message = "Obuna bo'lish holati tasdiqlanmadi",
                )
            } else {
                if (currentState == "FOLLOW") {
                    return@withTemporarySessionPage DomActionResult(
                        success = true,
                        isAlreadyInDesiredState = true,
                    )
                }
                if (currentState != "FOLLOWING" && currentState != "REQUESTED") {
                    return@withTemporarySessionPage DomActionResult(
                        success = false,
                        message = "Obunani uzish tugmasi topilmadi ($currentState)",
                    )
                }

                val openedMenu = evaluateString(wv, CLICK_FOLLOWING_JS)
                if (openedMenu != "CLICKED") {
                    return@withTemporarySessionPage DomActionResult(success = false, message = "Obuna tugmasini bosib bo'lmadi")
                }

                var confirmed = false
                for (attempt in 0 until 14) {
                    delay(280)
                    val stateNow = evaluateString(wv, checkScript)
                    if (stateNow == "FOLLOW") {
                        return@withTemporarySessionPage DomActionResult(success = true)
                    }
                    val clickConfirm = evaluateString(wv, CLICK_UNFOLLOW_CONFIRM_JS)
                    if (clickConfirm == "CLICKED") {
                        confirmed = true
                        break
                    }
                }

                if (!confirmed) {
                    return@withTemporarySessionPage DomActionResult(
                        success = false,
                        message = "Obunani uzishni tasdiqlash oynasi topilmadi",
                    )
                }

                for (attempt in 0 until 14) {
                    delay(350)
                    val next = evaluateString(wv, checkScript)
                    if (next == "FOLLOW") {
                        return@withTemporarySessionPage DomActionResult(success = true)
                    }
                    if (next == "RATE_LIMIT") {
                        return@withTemporarySessionPage DomActionResult(
                            success = false,
                            isRateLimited = true,
                            message = "Instagram vaqtinchalik cheklov qo'ydi. Biroz kuting.",
                        )
                    }
                    if (next == "CHALLENGE" || next == "LOGIN") {
                        return@withTemporarySessionPage DomActionResult(
                            success = false,
                            isChallenge = true,
                            message = "Instagram tasdiqlash so'ramoqda.",
                        )
                    }
                }
                return@withTemporarySessionPage DomActionResult(
                    success = false,
                    message = "Obunani uzish holati tasdiqlanmadi",
                )
            }
        }
    }

    private suspend fun evaluateString(wv: WebView, script: String): String {
        val deferred = CompletableDeferred<String>()
        withContext(Dispatchers.Main) {
            wv.evaluateJavascript(script) { raw ->
                val cleaned = raw?.trim()?.removeSurrounding("\"")?.replace("\\\"", "\"") ?: ""
                deferred.complete(cleaned)
            }
        }
        return try {
            withTimeout(5_000) { deferred.await() }
        } catch (_: TimeoutCancellationException) {
            ""
        }
    }

    private val EXTRACT_PAGE_MEDIA_ID_JS = """
        (function() {
          try {
            var href = (window.location && window.location.href || '').toLowerCase();
            if (href.indexOf('/accounts/login') >= 0) return 'LOGIN';
            if (href.indexOf('/challenge') >= 0 || href.indexOf('/checkpoint') >= 0) return 'CHALLENGE';
            var meta = document.querySelector('meta[property="al:ios:url"], meta[property="al:android:url"]');
            if (meta && meta.content) {
              var mm = meta.content.match(/id=(\d+)/);
              if (mm && mm[1]) return mm[1];
            }
            var html = document.documentElement ? document.documentElement.innerHTML : '';
            var m = html.match(/"media_id"\s*:\s*"(\d+)"/)
                 || html.match(/instagram:\/\/media\?id=(\d+)/)
                 || html.match(/"props"\s*:\s*\{[^}]*"media_id"\s*:\s*"(\d+)"/);
            return m ? m[1] : '';
          } catch (e) { return ''; }
        })();
    """.trimIndent()

    private val CHECK_COMMENT_INPUT_JS = """
        (function() {
          try {
            var href = (window.location && window.location.href || '').toLowerCase();
            if (href.indexOf('/accounts/login') >= 0) return 'LOGIN';
            if (href.indexOf('/challenge') >= 0 || href.indexOf('/checkpoint') >= 0) return 'CHALLENGE';
            var ta = document.querySelector('form textarea, textarea[aria-label], textarea[placeholder], textarea, form [contenteditable="true"], [role="textbox"][contenteditable="true"], div[contenteditable="true"]');
            return ta ? 'READY' : 'NONE';
          } catch(e) { return 'NONE'; }
        })();
    """.trimIndent()

    private val CLICK_OPEN_COMMENT_ICON_JS = """
        (function() {
          try {
            var keys = ['comment', 'comments', 'izoh', 'коммент', 'yorum'];
            var svgs = document.querySelectorAll('svg[aria-label], button[aria-label], [role="button"][aria-label]');
            for (var i = 0; i < svgs.length; i++) {
              var lbl = (svgs[i].getAttribute('aria-label') || '').toLowerCase();
              for (var k = 0; k < keys.length; k++) {
                if (lbl.indexOf(keys[k]) >= 0) {
                  var target = svgs[i].closest('button, [role="button"]') || svgs[i];
                  target.click();
                  return 'CLICKED';
                }
              }
            }
          } catch(e) {}
          return 'NONE';
        })();
    """.trimIndent()

    private fun buildSetAndSubmitCommentJs(commentText: String): String {
        val quotedText = JSONObject.quote(commentText)
        return """
            (function() {
              try {
                var ta = document.querySelector('form textarea, textarea[aria-label], textarea[placeholder], textarea, form [contenteditable="true"], [role="textbox"][contenteditable="true"], div[contenteditable="true"]');
                if (!ta) return 'NO_INPUT';
                ta.focus();
                if (ta.tagName === 'TEXTAREA') {
                  var lastVal = ta.value;
                  var setter = Object.getOwnPropertyDescriptor(window.HTMLTextAreaElement.prototype, 'value').set;
                  setter.call(ta, $quotedText);
                  if (ta._valueTracker) {
                    ta._valueTracker.setValue(lastVal);
                  }
                  ta.dispatchEvent(new Event('input', { bubbles: true }));
                  ta.dispatchEvent(new Event('change', { bubbles: true }));
                } else {
                  try {
                    document.execCommand('selectAll', false, null);
                    document.execCommand('insertText', false, $quotedText);
                  } catch(_) {
                    ta.textContent = $quotedText;
                  }
                  ta.dispatchEvent(new InputEvent('input', { bubbles: true, cancelable: true, inputType: 'insertText', data: $quotedText }));
                }
                setTimeout(function() {
                  try {
                    var form = ta.closest('form') || document;
                    var postLabels = ['post', 'chop etish', 'yuborish', 'joylash', 'опубликовать', 'отправить', 'paylaş', 'publicar', 'publier', 'send'];
                    var btns = form.querySelectorAll('button, [role="button"], div[role="button"]');
                    for (var i = 0; i < btns.length; i++) {
                      var t = (btns[i].innerText || btns[i].textContent || '').replace(/\s+/g, ' ').trim().toLowerCase();
                      var type = (btns[i].getAttribute('type') || '').toLowerCase();
                      if (type === 'submit' || postLabels.indexOf(t) >= 0) {
                        if (!btns[i].disabled && btns[i].getAttribute('aria-disabled') !== 'true') {
                          btns[i].click();
                          return;
                        }
                      }
                    }
                    if (ta.closest('form') && ta.closest('form').requestSubmit) {
                      ta.closest('form').requestSubmit();
                    } else {
                      ta.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true }));
                      ta.dispatchEvent(new KeyboardEvent('keyup', { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true }));
                    }
                  } catch(_) {}
                }, 420);
                return 'SUBMITTED';
              } catch(e) {
                return 'ERR';
              }
            })();
        """.trimIndent()
    }

    private val POLL_COMMENT_SUBMITTED_JS = """
        (function() {
          try {
            var href = (window.location && window.location.href || '').toLowerCase();
            if (href.indexOf('/accounts/login') >= 0) return 'LOGIN';
            if (href.indexOf('/challenge') >= 0 || href.indexOf('/checkpoint') >= 0) return 'CHALLENGE';
            var bodyTxt = (document.body && document.body.innerText || '').toLowerCase();
            if (bodyTxt.indexOf('try again later') >= 0 || bodyTxt.indexOf("couldn't post") >= 0) return 'RATE_LIMIT';
            var ta = document.querySelector('form textarea, textarea[aria-label], textarea[placeholder], textarea, form [contenteditable="true"], [role="textbox"][contenteditable="true"], div[contenteditable="true"]');
            if (!ta) return 'POSTED';
            var cur = (ta.tagName === 'TEXTAREA' ? (ta.value || '') : (ta.innerText || ta.textContent || '')).trim();
            if (cur === '') return 'POSTED';
            return 'WAIT';
          } catch(e) { return 'WAIT'; }
        })();
    """.trimIndent()

    private fun buildCheckMediaPageStateJs(
        like: Boolean,
        expectedUserId: String = "",
    ): String {
        val likeKeys = "['like','yoqdi','нравится','beğen','me gusta',\"j'aime\",'j’aime','curtir','gefällt mir','mi piace']"
        val unlikeKeys = "['unlike','yoqmadi','yoqmaslik','не нравится','beğenmekten vazgeç','ya no me gusta',\"je n'aime plus\",'je n’aime plus','descurtir','gefällt mir nicht mehr','non mi piace più']"
        val targetKeys = if (like) likeKeys else unlikeKeys
        val alreadyKeys = if (like) unlikeKeys else likeKeys
        val quotedUid = JSONObject.quote(expectedUserId.trim())
        return """
            (function() {
              try {
                var href = (window.location && window.location.href || '').toLowerCase();
                if (href.indexOf('instagram.com') < 0) return 'LOADING';
                var expUid = $quotedUid;
                if (expUid) {
                  var uidMatch = document.cookie.match(/(?:^|;\s*)ds_user_id=([^;]+)/);
                  if (!uidMatch || !uidMatch[1]) {
                    return 'LOGIN';
                  }
                  if (decodeURIComponent(uidMatch[1]).trim() !== expUid) {
                    return 'COOKIE_MISMATCH';
                  }
                }
                if (href.indexOf('/accounts/login') >= 0) return 'LOGIN';
                if (href.indexOf('/challenge') >= 0 || href.indexOf('/checkpoint') >= 0) return 'CHALLENGE';
                if (document.querySelector('input[name="username"], [role="dialog"] a[href*="/accounts/login"], header a[href*="/accounts/login"], form[action*="/accounts/login"]')) return 'LOGIN';
                var bodyTxt = (document.body && document.body.innerText || '').toLowerCase();
                if (bodyTxt.indexOf('try again later') >= 0 || bodyTxt.indexOf('we restrict certain activity') >= 0) return 'RATE_LIMIT';
                if (bodyTxt.indexOf("page isn't available") >= 0 || bodyTxt.indexOf('may be broken') >= 0) return 'NOT_FOUND';
                if (bodyTxt.indexOf('log in to like') >= 0 || bodyTxt.indexOf('sign up to see') >= 0) return 'LOGIN';

                var targets = $targetKeys;
                var already = $alreadyKeys;
                var els = document.querySelectorAll('svg[aria-label], button[aria-label], [role="button"][aria-label], a[aria-label], svg');
                for (var i = 0; i < els.length; i++) {
                  var el = els[i];
                  if (el.closest && el.closest('li, nav')) continue;
                  var lbl = (el.getAttribute && el.getAttribute('aria-label')) || '';
                  if (!lbl && el.tagName && el.tagName.toLowerCase() === 'svg') {
                    var t = el.querySelector('title');
                    if (t) lbl = t.textContent || '';
                  }
                  lbl = lbl.replace(/\s+/g, ' ').trim().toLowerCase();
                  if (!lbl) continue;
                  if (already.indexOf(lbl) < 0 && targets.indexOf(lbl) < 0) continue;
                  var btn = (el.closest && el.closest('button, [role="button"]')) || el;
                  var br = btn.getBoundingClientRect ? btn.getBoundingClientRect() : null;
                  var er = el.getBoundingClientRect ? el.getBoundingClientRect() : null;
                  var w = Math.max(br ? br.width : 0, er ? er.width : 0);
                  var h = Math.max(br ? br.height : 0, er ? er.height : 0);
                  if (w < 16 || h < 16) continue;
                  if (already.indexOf(lbl) >= 0) return 'ALREADY';
                  if (targets.indexOf(lbl) >= 0) return 'READY';
                }
                return 'LOADING';
              } catch(e) { return 'LOADING'; }
            })();
        """.trimIndent()
    }

    private fun buildClickLikeButtonJs(like: Boolean): String {
        val likeKeys = "['like','yoqdi','нравится','beğen','me gusta',\"j'aime\",'j’aime','curtir','gefällt mir','mi piace']"
        val unlikeKeys = "['unlike','yoqmadi','yoqmaslik','не нравится','beğenmekten vazgeç','ya no me gusta',\"je n'aime plus\",'je n’aime plus','descurtir','gefällt mir nicht mehr','non mi piace più']"
        val targetKeys = if (like) likeKeys else unlikeKeys
        val alreadyKeys = if (like) unlikeKeys else likeKeys
        return """
            (function() {
              try {
                var targets = $targetKeys;
                var already = $alreadyKeys;
                var els = document.querySelectorAll('svg[aria-label], button[aria-label], [role="button"][aria-label], a[aria-label], svg');
                for (var i = 0; i < els.length; i++) {
                  var el = els[i];
                  if (el.closest && el.closest('li, nav')) continue;
                  var lbl = (el.getAttribute && el.getAttribute('aria-label')) || '';
                  if (!lbl && el.tagName && el.tagName.toLowerCase() === 'svg') {
                    var t = el.querySelector('title');
                    if (t) lbl = t.textContent || '';
                  }
                  lbl = lbl.replace(/\s+/g, ' ').trim().toLowerCase();
                  if (!lbl) continue;
                  if (already.indexOf(lbl) < 0 && targets.indexOf(lbl) < 0) continue;
                  var btn = (el.closest && el.closest('button, [role="button"]')) || el;
                  var br = btn.getBoundingClientRect ? btn.getBoundingClientRect() : null;
                  var er = el.getBoundingClientRect ? el.getBoundingClientRect() : null;
                  var w = Math.max(br ? br.width : 0, er ? er.width : 0);
                  var h = Math.max(br ? br.height : 0, er ? er.height : 0);
                  if (w < 16 || h < 16) continue;
                  if (already.indexOf(lbl) >= 0) return 'ALREADY';
                  if (targets.indexOf(lbl) >= 0) {
                    try { btn.scrollIntoView({ block: 'center' }); } catch(_) {}
                    btn.click();
                    return 'CLICKED';
                  }
                }
              } catch(e) {}
              return 'NONE';
            })();
        """.trimIndent()
    }

    private fun buildCheckProfileStateJs(
        expectedUsername: String,
        expectedUserId: String = "",
    ): String {
        val quotedUser = JSONObject.quote(expectedUsername.lowercase())
        val quotedUid = JSONObject.quote(expectedUserId.trim())
        return """
        (function() {
          try {
            var href = (window.location && window.location.href || '').toLowerCase();
            if (href.indexOf('instagram.com') < 0) return 'LOADING';
            var expUid = $quotedUid;
            if (expUid) {
              var uidMatch = document.cookie.match(/(?:^|;\s*)ds_user_id=([^;]+)/);
              if (!uidMatch || !uidMatch[1]) {
                return 'LOGIN';
              }
              if (decodeURIComponent(uidMatch[1]).trim() !== expUid) {
                return 'COOKIE_MISMATCH';
              }
            }
            if (href.indexOf('/accounts/login') >= 0) return 'LOGIN';
            if (href.indexOf('/challenge') >= 0 || href.indexOf('/checkpoint') >= 0) return 'CHALLENGE';
            if (document.querySelector('input[name="username"], [role="dialog"] a[href*="/accounts/login"], header a[href*="/accounts/login"], form[action*="/accounts/login"]')) return 'LOGIN';
            if ($quotedUser && href.indexOf($quotedUser) < 0) return 'LOADING';
            var bodyTxt = (document.body && document.body.innerText || '').toLowerCase();
            if (bodyTxt.indexOf('try again later') >= 0 || bodyTxt.indexOf('we restrict certain activity') >= 0) return 'RATE_LIMIT';
            if (bodyTxt.indexOf("page isn't available") >= 0 || bodyTxt.indexOf('may be broken') >= 0) return 'NOT_FOUND';

            var followLabels = ['follow','follow back','подписаться','подписаться в ответ',"obuna bo'lish","obuna bo‘lish","obuna bo'ling","obuna bo‘ling",'kuzatish','takip et','seguir','suivre','folgen'];
            var followingLabels = ['following','вы подписаны','подписки','obunadasiz',"obuna bo'lgansiz","obuna bo‘lgansiz",'kuzatilmoqda','kuzatuvdasiz','takiptesin','siguiendo','abonné(e)'];
            var requestedLabels = ['requested','запрос отправлен',"so'rov yuborildi","so‘rov yuborildi",'istek gönderildi'];

            function isCandidateBtn(el) {
              if (!el || !el.getClientRects || el.getClientRects().length === 0) return false;
              if (el.closest && el.closest('a, ul, li')) return false;
              return true;
            }
            function normText(el) {
              return (el.innerText || el.textContent || '').replace(/\s+/g, ' ').trim().toLowerCase();
            }

            // 1. Prefer real <button> elements and check Follow labels FIRST so stats/tabs never cause false FOLLOWING
            var btns = document.querySelectorAll('header button, main button');
            for (var i = 0; i < btns.length; i++) {
              if (!isCandidateBtn(btns[i])) continue;
              var t = normText(btns[i]);
              if (!t || /\d/.test(t)) continue;
              if (followLabels.indexOf(t) >= 0) return 'FOLLOW';
            }
            for (var i = 0; i < btns.length; i++) {
              if (!isCandidateBtn(btns[i])) continue;
              var t = normText(btns[i]);
              if (!t || /\d/.test(t)) continue;
              if (requestedLabels.indexOf(t) >= 0) return 'REQUESTED';
              if (followingLabels.indexOf(t) >= 0) return 'FOLLOWING';
            }

            // 2. Fallback to [role="button"] strictly inside <header>, again prioritizing FOLLOW
            var roles = document.querySelectorAll('header [role="button"]');
            for (var i = 0; i < roles.length; i++) {
              if (!isCandidateBtn(roles[i])) continue;
              var t = normText(roles[i]);
              if (!t || /\d/.test(t)) continue;
              if (followLabels.indexOf(t) >= 0) return 'FOLLOW';
            }
            for (var i = 0; i < roles.length; i++) {
              if (!isCandidateBtn(roles[i])) continue;
              var t = normText(roles[i]);
              if (!t || /\d/.test(t)) continue;
              if (requestedLabels.indexOf(t) >= 0) return 'REQUESTED';
              if (followingLabels.indexOf(t) >= 0) return 'FOLLOWING';
            }
            return 'LOADING';
          } catch (e) {
            return 'LOADING';
          }
        })();
        """.trimIndent()
    }

    private val CLICK_FOLLOW_JS = """
        (function() {
          var followLabels = ['follow','follow back','подписаться','подписаться в ответ',"obuna bo'lish","obuna bo‘lish","obuna bo'ling","obuna bo‘ling",'kuzatish','takip et','seguir','suivre','folgen'];
          var els = document.querySelectorAll('header button, main button, header [role="button"]');
          for (var i = 0; i < els.length; i++) {
            if (!els[i].getClientRects || els[i].getClientRects().length === 0) continue;
            if (els[i].disabled || els[i].getAttribute('aria-disabled') === 'true') continue;
            if (els[i].closest && els[i].closest('a, ul, li')) continue;
            var t = (els[i].innerText || els[i].textContent || '').replace(/\s+/g, ' ').trim().toLowerCase();
            if (followLabels.indexOf(t) >= 0) {
              try { els[i].scrollIntoView({ block: 'center' }); } catch(_) {}
              els[i].click();
              return 'CLICKED';
            }
          }
          return 'NONE';
        })();
    """.trimIndent()

    private val CLICK_FOLLOWING_JS = """
        (function() {
          var labels = ['following','requested','вы подписаны','подписки','запрос отправлен','obunadasiz',"obuna bo'lgansiz","obuna bo‘lgansiz",'kuzatilmoqda','kuzatuvdasiz',"so'rov yuborildi","so‘rov yuborildi",'takiptesin','istek gönderildi','siguiendo','abonné(e)'];
          var els = document.querySelectorAll('header button, main button, header [role="button"]');
          for (var i = 0; i < els.length; i++) {
            if (!els[i].getClientRects || els[i].getClientRects().length === 0) continue;
            if (els[i].closest && els[i].closest('a, ul, li')) continue;
            var t = (els[i].innerText || els[i].textContent || '').replace(/\s+/g, ' ').trim().toLowerCase();
            if (labels.indexOf(t) >= 0) {
              try { els[i].scrollIntoView({ block: 'center' }); } catch(_) {}
              els[i].click();
              return 'CLICKED';
            }
          }
          return 'NONE';
        })();
    """.trimIndent()

    private val CLICK_UNFOLLOW_CONFIRM_JS = """
        (function() {
          var labels = ['unfollow','отменить подписку','отписаться','obunani bekor qilish','obunadan chiqish','takibi bırak','takipten çık','dejar de seguir','ne plus suivre'];
          var els = document.querySelectorAll('[role="dialog"] button, [role="dialog"] [role="button"], button, [role="button"]');
          for (var i = 0; i < els.length; i++) {
            var t = (els[i].innerText || els[i].textContent || '').replace(/\s+/g, ' ').trim().toLowerCase();
            if (labels.indexOf(t) >= 0) {
              els[i].click();
              return 'CLICKED';
            }
          }
          return 'NONE';
        })();
    """.trimIndent()
}
