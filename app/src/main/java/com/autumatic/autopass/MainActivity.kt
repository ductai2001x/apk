package com.autumatic.autopass

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import kotlin.random.Random

class MainActivity : AppCompatActivity() {

    companion object {
        private const val PREF_MONGODB_URI = "mongodb_uri"
        private const val PREF_INITIAL_URI_PROMPT_SHOWN = "initial_uri_prompt_shown"
    }

    private enum class StepState {
        IDLE,
        UT_LOGIN,
        UT_WAIT_LOGIN_RESULT,
        UT_CHANGE_PASSWORD,
        UT_WAIT_PASSWORD_DONE,
        TSM_LOGIN,
        TSM_WAIT_LOGIN_RESULT,
        TSM_USER_UPDATE,
        TSM_WAIT_LOGOUT
    }

    private lateinit var spinnerMode: Spinner
    private lateinit var tvStatus: TextView
    private lateinit var webView: WebView
    private lateinit var btnConfig: Button
    private lateinit var btnStart: Button
    private lateinit var btnBack: Button
    private lateinit var btnReload: Button
    private lateinit var btnFill: Button
    private lateinit var btnDone: Button
    private lateinit var btnSkip: Button

    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(Dispatchers.Main + Job())

    private var queue: MutableList<AccountTask> = mutableListOf()
    private var currentTask: AccountTask? = null
    private var currentNewPassword: String = ""
    private var currentTaskRetryCount = 0
    private var stepState: StepState = StepState.IDLE
    private var totalCount = 0
    private var doneCount = 0
    private var isProcessingTransition = false

    private val prefs by lazy { getSharedPreferences("autopass_prefs", MODE_PRIVATE) }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        spinnerMode = findViewById(R.id.spinnerMode)
        tvStatus = findViewById(R.id.tvStatus)
        webView = findViewById(R.id.webView)
        btnConfig = findViewById(R.id.btnConfig)
        btnStart = findViewById(R.id.btnStart)
        btnBack = findViewById(R.id.btnBack)
        btnReload = findViewById(R.id.btnReload)
        btnFill = findViewById(R.id.btnFill)
        btnDone = findViewById(R.id.btnDone)
        btnSkip = findViewById(R.id.btnSkip)

        val modes = listOf("Tất cả (UnlockTool + TSM)", "Chỉ UnlockTool", "Chỉ TSM")
        spinnerMode.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, modes)

        setupWebView()

        btnConfig.setOnClickListener { showMongoConfigDialog() }
        btnStart.setOnClickListener { startBatch() }
        btnBack.setOnClickListener {
            if (webView.canGoBack()) {
                webView.goBack()
            } else {
                Toast.makeText(this, "Không thể quay lại thêm.", Toast.LENGTH_SHORT).show()
            }
        }
        btnReload.setOnClickListener { webView.reload() }
        btnFill.setOnClickListener { fillCurrentPageManually() }
        btnDone.setOnClickListener { markCurrentSuccessAndNext() }
        btnSkip.setOnClickListener { rollbackCurrentAndNext("Người dùng bỏ qua", allowRetry = false) }

        if (!prefs.getBoolean(PREF_INITIAL_URI_PROMPT_SHOWN, false) && getMongoUri().isEmpty()) {
            prefs.edit().putBoolean(PREF_INITIAL_URI_PROMPT_SHOWN, true).apply()
            showMongoConfigDialog()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            userAgentString = userAgentString.replace("; wv", "")
        }

        webView.webChromeClient = WebChromeClient()
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                return false
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (url != null) {
                    handlePageFinished(url)
                }
            }
        }
    }

    private fun showMongoConfigDialog() {
        val input = EditText(this).apply {
            hint = "mongodb+srv://user:pass@cluster.mongodb.net/thuetooll"
            setText(getMongoUri())
        }
        AlertDialog.Builder(this)
            .setTitle("Cấu hình MONGODB_URI")
            .setView(input)
            .setPositiveButton("Lưu") { _, _ ->
                prefs.edit().putString(PREF_MONGODB_URI, input.text.toString().trim()).apply()
                Toast.makeText(this, "Đã lưu MONGODB_URI", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Hủy", null)
            .show()
    }

    private fun getMongoUri(): String {
        return prefs.getString(PREF_MONGODB_URI, "")?.trim().orEmpty()
    }

    private fun startBatch() {
        val uri = getMongoUri()
        if (uri.isEmpty()) {
            Toast.makeText(this, "Hãy cấu hình MONGODB_URI bằng nút MongoDB.", Toast.LENGTH_SHORT).show()
            return
        }

        val toolTypes = when (spinnerMode.selectedItemPosition) {
            1 -> listOf("unlocktool")
            2 -> listOf("tsm", "tsm_tool")
            else -> listOf("unlocktool", "tsm", "tsm_tool")
        }

        btnStart.isEnabled = false
        updateStatus("Đang kết nối MongoDB để lấy danh sách waiting...")

        scope.launch {
            try {
                val tasks = withContext(Dispatchers.IO) {
                    MongoRepository(uri).fetchAndLockAccounts(toolTypes)
                }
                if (tasks.isEmpty()) {
                    updateStatus("Không có tài khoản nào ở trạng thái 'waiting'.")
                    btnStart.isEnabled = true
                    return@launch
                }
                queue = tasks.toMutableList()
                totalCount = tasks.size
                doneCount = 0
                processNextTask()
            } catch (e: Exception) {
                updateStatus("Lỗi MongoDB: ${e.message}")
                btnStart.isEnabled = true
            }
        }
    }

    private fun generateNewPassword(prefix: String = "Tul", length: Int = 7): String {
        val chars = "abcdefghijklmnopqrstuvwxyz0123456789"
        val sb = StringBuilder(prefix)
        repeat(length) {
            sb.append(chars[Random.nextInt(chars.length)])
        }
        return sb.toString()
    }

    private fun clearSessionAndLoad(url: String) {
        // Chỉ xóa cookie đăng nhập của web, giữ nguyên cf_clearance của Cloudflare
        val cm = CookieManager.getInstance()
        val domain = if ("unlocktool.net" in url) "https://unlocktool.net" else "https://tsm-tool.com"
        for (name in listOf("sessionid", "PHPSESSID", "csrftoken")) {
            cm.setCookie(domain, "$name=; Max-Age=0; path=/")
        }
        cm.flush()
        webView.loadUrl(url)
    }

    private fun processNextTask() {
        mainHandler.removeCallbacksAndMessages(null)
        isProcessingTransition = false

        if (queue.isEmpty()) {
            currentTask = null
            stepState = StepState.IDLE
            btnStart.isEnabled = true
            updateStatus("Hoàn tất! Thành công $doneCount/$totalCount tài khoản.")
            return
        }

        val task = queue.removeAt(0)
        currentTask = task
        currentTaskRetryCount = 0
        startTaskAttempt(task)
    }

    private fun startTaskAttempt(task: AccountTask) {
        mainHandler.removeCallbacksAndMessages(null)
        isProcessingTransition = false
        currentNewPassword = generateNewPassword()

        val index = totalCount - queue.size
        val retryTag = if (currentTaskRetryCount > 0) " (Thử lại lần ${currentTaskRetryCount + 1}/2)" else ""
        if (task.toolType == "unlocktool") {
            stepState = StepState.UT_LOGIN
            updateStatus("[$index/$totalCount] UnlockTool: ${task.username}$retryTag | Mở trang login...")
            clearSessionAndLoad("https://unlocktool.net/post-in/")
        } else {
            stepState = StepState.TSM_LOGIN
            updateStatus("[$index/$totalCount] TSM: ${task.username}$retryTag | Mở trang login...")
            clearSessionAndLoad("https://tsm-tool.com/login")
        }
    }

    private fun isCloudflareInterstitialTitle(title: String?): Boolean {
        val t = title?.lowercase().orEmpty()
        return "just a moment" in t ||
            "attention required" in t ||
            "security verification" in t ||
            "checking your browser" in t
    }

    private fun handlePageFinished(url: String) {
        val task = currentTask ?: return
        val lowerUrl = url.lowercase()

        // Tuyệt đối không chèn JS trong lúc Cloudflare đang xác minh trang
        if (isCloudflareInterstitialTitle(webView.title)) {
            updateStatus("Cloudflare đang xác minh — vui lòng tích ô (nếu có) và chờ tải xong...")
            return
        }

        when (stepState) {
            StepState.UT_LOGIN -> {
                if ("/post-in" in lowerUrl) {
                    mainHandler.removeCallbacksAndMessages(null)
                    updateStatus("UnlockTool (${task.username}): Chờ 2s để form & xác minh hiển thị...")
                    mainHandler.postDelayed({
                        fillUnlockToolLogin(task)
                        pollAndAutoSubmitLogin(isUnlockTool = true, task = task, attempt = 0)
                    }, 2000L)
                } else if ("unlocktool.net" in lowerUrl && "/password-change" !in lowerUrl) {
                    stepState = StepState.UT_CHANGE_PASSWORD
                    updateStatus("UnlockTool (${task.username}): Đăng nhập OK! Mở trang đổi mật khẩu...")
                    webView.loadUrl("https://unlocktool.net/password-change/")
                }
            }

            StepState.UT_WAIT_LOGIN_RESULT -> {
                if ("/post-in" in lowerUrl) {
                    webView.evaluateJavascript(
                        "(function(){ var t=(document.body?document.body.innerText:'').toLowerCase(); return t.indexOf('please enter a correct')!==-1 || t.indexOf('invalid')!==-1 || t.indexOf('incorrect')!==-1 || t.indexOf('verification failed')!==-1; })();"
                    ) { isErr ->
                        if (isErr == "true") {
                            mainHandler.removeCallbacksAndMessages(null)
                            rollbackCurrentAndNext("UnlockTool đăng nhập thất bại")
                        }
                    }
                } else if ("unlocktool.net" in lowerUrl && "/password-change" !in lowerUrl) {
                    mainHandler.removeCallbacksAndMessages(null)
                    stepState = StepState.UT_CHANGE_PASSWORD
                    updateStatus("UnlockTool (${task.username}): Đăng nhập OK! Mở trang đổi mật khẩu...")
                    webView.loadUrl("https://unlocktool.net/password-change/")
                }
            }

            StepState.UT_CHANGE_PASSWORD -> {
                if ("/password-change/done" in lowerUrl) {
                    markCurrentSuccessAndNext()
                } else if ("/password-change" in lowerUrl) {
                    updateStatus("UnlockTool (${task.username}): Đang điền & gửi mật khẩu mới: $currentNewPassword")
                    mainHandler.removeCallbacksAndMessages(null)
                    mainHandler.postDelayed({
                        fillAndSubmitUnlockToolPassword(task.currentPassword, currentNewPassword)
                    }, 1500L)
                }
            }

            StepState.UT_WAIT_PASSWORD_DONE -> {
                if ("/password-change/done" in lowerUrl) {
                    mainHandler.removeCallbacksAndMessages(null)
                    markCurrentSuccessAndNext()
                } else if ("/password-change" in lowerUrl) {
                    webView.evaluateJavascript(
                        "(function(){ var t=(document.body?document.body.innerText:'').toLowerCase(); return t.indexOf('your old password was entered incorrectly')!==-1 || t.indexOf('password change successful')!==-1 ? t : ''; })();"
                    ) { textJson ->
                        val lower = textJson.lowercase()
                        if ("password change successful" in lower) {
                            mainHandler.removeCallbacksAndMessages(null)
                            markCurrentSuccessAndNext()
                        } else if ("incorrectly" in lower) {
                            mainHandler.removeCallbacksAndMessages(null)
                            rollbackCurrentAndNext("UnlockTool báo mật khẩu cũ không đúng")
                        }
                    }
                }
            }

            StepState.TSM_LOGIN -> {
                if ("/login" in lowerUrl || "/sign-in" in lowerUrl) {
                    mainHandler.removeCallbacksAndMessages(null)
                    updateStatus("TSM (${task.username}): Chờ 2s để tải form...")
                    mainHandler.postDelayed({
                        fillTsmLogin(task)
                        pollAndAutoSubmitLogin(isUnlockTool = false, task = task, attempt = 0)
                    }, 2000L)
                } else if ("tsm-tool.com" in lowerUrl && "act=userupdate" !in lowerUrl) {
                    checkTsmLoggedInAndGoUpdate(task)
                }
            }

            StepState.TSM_WAIT_LOGIN_RESULT -> {
                webView.evaluateJavascript(
                    "(function(){ var t=(document.body?document.body.innerText:'').toLowerCase(); return t.indexOf('wrong credentials')!==-1 || t.indexOf('not activated')!==-1; })();"
                ) { isErr ->
                    if (isErr == "true") {
                        mainHandler.removeCallbacksAndMessages(null)
                        rollbackCurrentAndNext("TSM sai tài khoản/mật khẩu")
                    } else if ("tsm-tool.com" in lowerUrl && "act=userupdate" !in lowerUrl) {
                        checkTsmLoggedInAndGoUpdate(task)
                    }
                }
            }

            StepState.TSM_USER_UPDATE -> {
                if ("act=userupdate" in lowerUrl || "user-update" in lowerUrl) {
                    updateStatus("TSM (${task.username}): Đang điền & gửi mật khẩu mới: $currentNewPassword")
                    mainHandler.removeCallbacksAndMessages(null)
                    mainHandler.postDelayed({
                        fillAndSubmitTsmPassword(currentNewPassword)
                    }, 1500L)
                }
            }

            StepState.TSM_WAIT_LOGOUT -> {
                if ("/login" in lowerUrl || "/sign-in" in lowerUrl || "/signin" in lowerUrl || "act=login" in lowerUrl) {
                    mainHandler.removeCallbacksAndMessages(null)
                    markCurrentSuccessAndNext()
                } else if ("tsm-tool.com" in lowerUrl && "act=userupdate" !in lowerUrl && "user-update" !in lowerUrl) {
                    // Trên mobile, TSM đổi mật khẩu xong có thể quay về trang chủ ở trạng thái đã đăng xuất
                    webView.evaluateJavascript(
                        "(function(){ var h=(document.body?document.body.innerHTML:'').toLowerCase(); var t=(document.body?document.body.innerText:'').toLowerCase(); var loggedOut = h.indexOf('act=logout')===-1 && h.indexOf('?act=userupdate')===-1 && !document.querySelector('#quickBtn'); return loggedOut || !!document.querySelector(\"input[type='password']\") || t.indexOf('sign in')!==-1 || t.indexOf('login')!==-1; })();"
                    ) { result ->
                        if (result == "true") {
                            mainHandler.removeCallbacksAndMessages(null)
                            markCurrentSuccessAndNext()
                        }
                    }
                }
            }

            StepState.IDLE -> Unit
        }
    }

    private fun fillCurrentPageManually() {
        val task = currentTask ?: return
        when (stepState) {
            StepState.UT_LOGIN -> fillUnlockToolLogin(task)
            StepState.UT_CHANGE_PASSWORD -> fillAndSubmitUnlockToolPassword(task.currentPassword, currentNewPassword)
            StepState.TSM_LOGIN -> fillTsmLogin(task)
            StepState.TSM_USER_UPDATE -> fillAndSubmitTsmPassword(currentNewPassword)
            else -> Toast.makeText(this, "Không có form cần điền ở bước này.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun pollAndAutoSubmitLogin(isUnlockTool: Boolean, task: AccountTask, attempt: Int) {
        if (currentTask?.id != task.id) return
        if (attempt > 60) {
            rollbackCurrentAndNext("Hết thời gian chờ xác minh/đăng nhập")
            return
        }

        val checkJs = if (isUnlockTool) {
            """
            (function() {
                if (!document.querySelector("input[type='password']")) return "NO_BTN";
                var cf = document.querySelector("input[name='cf-turnstile-response']");
                var tokenReady = !!(cf && cf.value && cf.value.trim().length > 10);
                if (!tokenReady) return "WAIT_TURNSTILE";
                var btn = document.querySelector("button[type='submit'], input[type='submit']")
                    || Array.from(document.querySelectorAll("button")).find(function(b) {
                        var txt = (b.innerText || b.textContent || "").toLowerCase();
                        return txt.indexOf("login") !== -1 || txt.indexOf("sign in") !== -1;
                    });
                if (btn) {
                    btn.click();
                    return "CLICKED";
                }
                return "NO_BTN";
            })();
            """.trimIndent()
        } else {
            """
            (function() {
                if (!document.querySelector("input[type='password']")) return "NO_BTN";
                var cf = document.querySelector("input[name='cf-turnstile-response']");
                var hasTurnstile = !!cf || !!document.querySelector("iframe[src*='challenges.cloudflare.com'], iframe[src*='turnstile'], .cf-turnstile");
                var tokenReady = !hasTurnstile || (cf && cf.value && cf.value.trim().length > 10);
                if (!tokenReady) return "WAIT_TURNSTILE";
                var btn = document.querySelector("button[type='submit'], input[type='submit']")
                    || Array.from(document.querySelectorAll("button")).find(function(b) {
                        var txt = (b.innerText || b.textContent || "").toLowerCase();
                        return txt.indexOf("login") !== -1 || txt.indexOf("sign in") !== -1;
                    });
                if (btn) {
                    btn.click();
                    return "CLICKED";
                }
                return "NO_BTN";
            })();
            """.trimIndent()
        }

        webView.evaluateJavascript(checkJs) { raw ->
            val res = raw.trim('"')
            when (res) {
                "CLICKED" -> {
                    stepState = if (isUnlockTool) StepState.UT_WAIT_LOGIN_RESULT else StepState.TSM_WAIT_LOGIN_RESULT
                    updateStatus("${if (isUnlockTool) "UnlockTool" else "TSM"} (${task.username}): Đã tự bấm Login, đang chờ phản hồi...")
                    mainHandler.postDelayed({
                        if (currentTask?.id == task.id &&
                            (stepState == StepState.UT_WAIT_LOGIN_RESULT || stepState == StepState.TSM_WAIT_LOGIN_RESULT)
                        ) {
                            rollbackCurrentAndNext("Đăng nhập không thành công (timeout)")
                        }
                    }, 15000L)
                }
                "WAIT_TURNSTILE" -> {
                    if (attempt == 0) {
                        updateStatus("${if (isUnlockTool) "UnlockTool" else "TSM"} (${task.username}): Hãy tích ô xác minh — app sẽ tự bấm Login ngay sau đó!")
                    }
                    mainHandler.postDelayed({
                        pollAndAutoSubmitLogin(isUnlockTool, task, attempt + 1)
                    }, 800L)
                }
                else -> {
                    mainHandler.postDelayed({
                        pollAndAutoSubmitLogin(isUnlockTool, task, attempt + 1)
                    }, 800L)
                }
            }
        }
    }

    private fun checkTsmLoggedInAndGoUpdate(task: AccountTask) {
        webView.evaluateJavascript(
            "(function(){ var h=document.body?document.body.innerHTML.toLowerCase():''; return h.indexOf('logout')!==-1 || h.indexOf('userupdate')!==-1; })();"
        ) { result ->
            if (result == "true") {
                mainHandler.removeCallbacksAndMessages(null)
                stepState = StepState.TSM_USER_UPDATE
                updateStatus("TSM (${task.username}): Đăng nhập OK! Mở trang đổi mật khẩu...")
                webView.loadUrl("https://tsm-tool.com/?act=UserUpdate")
            }
        }
    }

    private fun fillUnlockToolLogin(task: AccountTask) {
        val u = JSONObject.quote(task.username)
        val p = JSONObject.quote(task.currentPassword)
        val js = """
            (function() {
                function setVal(el, val) {
                    if (!el) return false;
                    el.focus();
                    el.value = val;
                    el.dispatchEvent(new Event('input', { bubbles: true }));
                    el.dispatchEvent(new Event('change', { bubbles: true }));
                    return true;
                }
                var uEl = document.querySelector("input[name='username'], #username, #id_username, input[type='text']");
                var pEl = document.querySelector("input[name='password'], #password, #id_password, input[type='password']");
                setVal(uEl, $u);
                setVal(pEl, $p);
            })();
        """.trimIndent()
        webView.evaluateJavascript(js, null)
        updateStatus("UnlockTool (${task.username}): Đã điền sẵn! Hãy tích xác minh (nếu có) rồi bấm Login.")
    }

    private fun fillAndSubmitUnlockToolPassword(oldPass: String, newPass: String) {
        val task = currentTask ?: return
        stepState = StepState.UT_WAIT_PASSWORD_DONE
        val o = JSONObject.quote(oldPass)
        val n = JSONObject.quote(newPass)
        val js = """
            (function() {
                function setVal(el, val) {
                    if (!el) return;
                    el.focus();
                    el.value = val;
                    el.dispatchEvent(new Event('input', { bubbles: true }));
                    el.dispatchEvent(new Event('change', { bubbles: true }));
                }
                setVal(document.querySelector("input[name='old_password']"), $o);
                setVal(document.querySelector("input[name='new_password1']"), $n);
                setVal(document.querySelector("input[name='new_password2']"), $n);
                var btn = document.querySelector("button[type='submit'], input[type='submit']");
                if (btn) btn.click();
            })();
        """.trimIndent()
        webView.evaluateJavascript(js, null)

        // Timeout 15s giống main.py: nếu không sang /done thì rollback về waiting
        mainHandler.postDelayed({
            if (currentTask?.id == task.id && stepState == StepState.UT_WAIT_PASSWORD_DONE) {
                rollbackCurrentAndNext("UnlockTool không xác nhận đổi mật khẩu thành công sau 15s")
            }
        }, 15000L)
    }

    private fun fillTsmLogin(task: AccountTask) {
        val u = JSONObject.quote(task.username)
        val p = JSONObject.quote(task.currentPassword)
        val js = """
            (function() {
                function setVal(el, val) {
                    if (!el) return false;
                    el.focus();
                    el.value = val;
                    el.dispatchEvent(new Event('input', { bubbles: true }));
                    el.dispatchEvent(new Event('change', { bubbles: true }));
                    return true;
                }
                var uEl = document.querySelector("input[name='email'], input[name='username'], #username, input[type='email'], input[type='text']");
                var pEl = document.querySelector("input[name='password'], #password, input[type='password']");
                setVal(uEl, $u);
                setVal(pEl, $p);
            })();
        """.trimIndent()
        webView.evaluateJavascript(js, null)
        updateStatus("TSM (${task.username}): Đã điền sẵn! Hãy tích xác minh (nếu có) rồi bấm Login.")
    }

    private fun fillAndSubmitTsmPassword(newPass: String) {
        val task = currentTask ?: return
        val n = JSONObject.quote(newPass)
        stepState = StepState.TSM_WAIT_LOGOUT
        val js = """
            (function() {
                var pEl = document.querySelector("#password, input[name='password']");
                if (pEl) {
                    pEl.focus();
                    pEl.value = $n;
                    pEl.dispatchEvent(new Event('input', { bubbles: true }));
                    pEl.dispatchEvent(new Event('change', { bubbles: true }));
                }
                var btn = document.querySelector("#quickBtn") || Array.from(document.querySelectorAll("button")).find(b => b.textContent.includes("Update Profile"));
                if (btn) btn.click();
            })();
        """.trimIndent()
        webView.evaluateJavascript(js, null)

        // Giống run2.py: chờ tối đa 20s xem TSM có tự logout không; không logout = thất bại -> rollback
        mainHandler.postDelayed({
            if (currentTask?.id == task.id && stepState == StepState.TSM_WAIT_LOGOUT) {
                rollbackCurrentAndNext("TSM không tự logout sau 20s (chưa xác nhận đổi MK)")
            }
        }, 20000L)
    }

    private fun markCurrentSuccessAndNext() {
        val task = currentTask ?: return
        if (isProcessingTransition) return
        isProcessingTransition = true

        val uri = getMongoUri()
        val newPw = currentNewPassword
        updateStatus("Đang lưu mật khẩu mới cho ${task.username} lên MongoDB...")

        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    MongoRepository(uri).markSuccess(task.id, newPw)
                }
                doneCount++
                Toast.makeText(
                    this@MainActivity,
                    "OK: ${task.username} -> $newPw",
                    Toast.LENGTH_SHORT
                ).show()
                processNextTask()
            } catch (e: Exception) {
                isProcessingTransition = false
                updateStatus("Lỗi cập nhật MongoDB cho ${task.username}: ${e.message}")
            }
        }
    }

    private fun rollbackCurrentAndNext(reason: String, allowRetry: Boolean = true) {
        val task = currentTask ?: return
        if (isProcessingTransition) return
        isProcessingTransition = true

        if (allowRetry && currentTaskRetryCount < 1) {
            currentTaskRetryCount++
            updateStatus("${task.username} lỗi ($reason) — tự động thử lại lần 2...")
            mainHandler.postDelayed({
                startTaskAttempt(task)
            }, 1500L)
            return
        }

        val uri = getMongoUri()
        updateStatus("Đang trả ${task.username} về 'waiting' ($reason)...")

        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    MongoRepository(uri).rollbackFailure(task.id)
                }
            } catch (_: Exception) {
            }
            processNextTask()
        }
    }

    private fun updateStatus(msg: String) {
        tvStatus.text = msg
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
