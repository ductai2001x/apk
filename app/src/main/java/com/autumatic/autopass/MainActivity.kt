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
        UT_CHANGE_PASSWORD,
        TSM_LOGIN,
        TSM_USER_UPDATE,
        TSM_WAIT_LOGOUT
    }

    private lateinit var spinnerMode: Spinner
    private lateinit var tvStatus: TextView
    private lateinit var webView: WebView
    private lateinit var btnConfig: Button
    private lateinit var btnStart: Button
    private lateinit var btnFill: Button
    private lateinit var btnDone: Button
    private lateinit var btnSkip: Button

    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(Dispatchers.Main + Job())

    private var queue: MutableList<AccountTask> = mutableListOf()
    private var currentTask: AccountTask? = null
    private var currentNewPassword: String = ""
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
        btnFill = findViewById(R.id.btnFill)
        btnDone = findViewById(R.id.btnDone)
        btnSkip = findViewById(R.id.btnSkip)

        val modes = listOf("Tất cả (UnlockTool + TSM)", "Chỉ UnlockTool", "Chỉ TSM")
        spinnerMode.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, modes)

        setupWebView()

        btnConfig.setOnClickListener { showMongoConfigDialog() }
        btnStart.setOnClickListener { startBatch() }
        btnFill.setOnClickListener { fillCurrentPageManually() }
        btnDone.setOnClickListener { markCurrentSuccessAndNext() }
        btnSkip.setOnClickListener { rollbackCurrentAndNext("Người dùng bỏ qua") }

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
        CookieManager.getInstance().removeSessionCookies {
            CookieManager.getInstance().flush()
            webView.loadUrl(url)
        }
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
        currentNewPassword = generateNewPassword()

        val index = totalCount - queue.size
        if (task.toolType == "unlocktool") {
            stepState = StepState.UT_LOGIN
            updateStatus("[$index/$totalCount] UnlockTool: ${task.username} | Mở trang login...")
            clearSessionAndLoad("https://unlocktool.net/post-in/")
        } else {
            stepState = StepState.TSM_LOGIN
            updateStatus("[$index/$totalCount] TSM: ${task.username} | Mở trang login...")
            clearSessionAndLoad("https://tsm-tool.com/login")
        }
    }

    private fun handlePageFinished(url: String) {
        val task = currentTask ?: return
        val lowerUrl = url.lowercase()

        when (stepState) {
            StepState.UT_LOGIN -> {
                if ("/post-in" in lowerUrl) {
                    updateStatus("UnlockTool (${task.username}): Chờ 2s để tải & bạn tích xác minh...")
                    mainHandler.removeCallbacksAndMessages(null)
                    mainHandler.postDelayed({
                        fillUnlockToolLogin(task)
                    }, 2000L)
                } else if ("unlocktool.net" in lowerUrl && "/password-change" !in lowerUrl) {
                    // Đã đăng nhập thành công -> chuyển sang trang đổi mật khẩu
                    stepState = StepState.UT_CHANGE_PASSWORD
                    updateStatus("UnlockTool (${task.username}): Đang mở trang đổi mật khẩu...")
                    webView.loadUrl("https://unlocktool.net/password-change/")
                }
            }

            StepState.UT_CHANGE_PASSWORD -> {
                if ("/password-change/done" in lowerUrl) {
                    markCurrentSuccessAndNext()
                } else if ("/password-change" in lowerUrl) {
                    updateStatus("UnlockTool (${task.username}): Đang điền mật khẩu mới: $currentNewPassword")
                    mainHandler.postDelayed({
                        fillAndSubmitUnlockToolPassword(task.currentPassword, currentNewPassword)
                    }, 1500L)
                }
            }

            StepState.TSM_LOGIN -> {
                if ("/login" in lowerUrl || "/sign-in" in lowerUrl) {
                    updateStatus("TSM (${task.username}): Chờ 2s để tải & bạn tích xác minh (nếu có)...")
                    mainHandler.removeCallbacksAndMessages(null)
                    mainHandler.postDelayed({
                        fillTsmLogin(task)
                    }, 2000L)
                } else if ("tsm-tool.com" in lowerUrl && "act=userupdate" !in lowerUrl) {
                    // Kiểm tra xem đã login chưa
                    webView.evaluateJavascript(
                        "(function(){ var h=document.body?document.body.innerHTML.toLowerCase():''; return h.indexOf('logout')!==-1 || h.indexOf('userupdate')!==-1; })();"
                    ) { result ->
                        if (result == "true") {
                            stepState = StepState.TSM_USER_UPDATE
                            updateStatus("TSM (${task.username}): Đang mở trang đổi mật khẩu...")
                            webView.loadUrl("https://tsm-tool.com/?act=UserUpdate")
                        }
                    }
                }
            }

            StepState.TSM_USER_UPDATE -> {
                if ("act=userupdate" in lowerUrl || "user-update" in lowerUrl) {
                    updateStatus("TSM (${task.username}): Đang điền mật khẩu mới: $currentNewPassword")
                    mainHandler.postDelayed({
                        fillAndSubmitTsmPassword(currentNewPassword)
                    }, 1500L)
                }
            }

            StepState.TSM_WAIT_LOGOUT -> {
                if ("/login" in lowerUrl || "/sign-in" in lowerUrl || "act=login" in lowerUrl) {
                    markCurrentSuccessAndNext()
                } else {
                    webView.evaluateJavascript(
                        "(function(){ return !!document.querySelector(\"input[type='password']\") && !document.querySelector('#quickBtn'); })();"
                    ) { result ->
                        if (result == "true") {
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
                var btn = document.querySelector("button[type='submit']");
                if (btn) btn.click();
            })();
        """.trimIndent()
        webView.evaluateJavascript(js, null)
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

    private fun rollbackCurrentAndNext(reason: String) {
        val task = currentTask ?: return
        if (isProcessingTransition) return
        isProcessingTransition = true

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
