package com.litho.cairn.plugin

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.util.Base64
import android.view.LayoutInflater
import android.view.View
import android.widget.Toast
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.tabs.TabLayout
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.litho.cairn.data.model.InstalledPlugin
import com.litho.cairn.data.model.PluginLoginMethod
import com.litho.cairn.data.model.PluginLoginStatus
import com.litho.cairn.data.model.PluginQrStatus
import com.litho.cairn.databinding.DialogPluginLoginBinding
import com.litho.cairn.flavor.OnlineSourceEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Multi-method plugin authentication sheet (`full` flavor).
 * Supports QR scan polling, SMS captcha, password, and Cookie login based on each plugin's capabilities.
 */
class PluginLoginDialog(
    private val context: Context,
    private val scope: CoroutineScope,
    private val engine: OnlineSourceEngine,
    private val plugin: InstalledPlugin,
    private val initialStatus: PluginLoginStatus?,
    private val onStatusChanged: (PluginLoginStatus?) -> Unit
) {
    private val dialog = BottomSheetDialog(context)
    private val binding = DialogPluginLoginBinding.inflate(LayoutInflater.from(context))

    private var qrPollJob: Job? = null
    private var countdownJob: Job? = null
    private var activeMethods: List<String> = emptyList()

    fun show() {
        dialog.setContentView(binding.root)
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.behavior.skipCollapsed = true

        binding.textLoginTitle.text = plugin.name
        binding.textLoginSubtitle.text = "v${plugin.version} · ${plugin.author}"
        binding.btnCloseLogin.setOnClickListener { dialog.dismiss() }

        dialog.setOnDismissListener {
            qrPollJob?.cancel()
            countdownJob?.cancel()
        }

        setupMethodTabs()
        setupListeners()

        if (initialStatus != null) {
            renderState(initialStatus)
        } else {
            renderState(PluginLoginStatus(loggedIn = false))
        }

        scope.launch {
            val latest = engine.getLoginStatus(plugin.id)
            if (dialog.isShowing && latest != null) {
                renderState(latest)
                onStatusChanged(latest)
            }
        }

        dialog.show()
    }

    private fun setupMethodTabs() {
        val declared = plugin.capabilities.loginMethods
        activeMethods = if (declared.isNotEmpty()) {
            declared
        } else {
            listOf(PluginLoginMethod.COOKIE)
        }
        binding.tabLoginMethods.removeAllTabs()
        for (method in activeMethods) {
            val label = when (method) {
                PluginLoginMethod.QR -> "扫码登录"
                PluginLoginMethod.CAPTCHA -> "验证码"
                PluginLoginMethod.PASSWORD -> "密码登录"
                PluginLoginMethod.COOKIE -> "Cookie"
                else -> method
            }
            binding.tabLoginMethods.addTab(binding.tabLoginMethods.newTab().setText(label).setTag(method))
        }
        binding.tabLoginMethods.visibility = if (activeMethods.size > 1) View.VISIBLE else View.GONE
        binding.tabLoginMethods.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                switchMethodPanel(tab.tag as? String ?: PluginLoginMethod.COOKIE)
            }
            override fun onTabUnselected(tab: TabLayout.Tab) = Unit
            override fun onTabReselected(tab: TabLayout.Tab) = Unit
        })
    }

    private fun setupListeners() {
        binding.btnRefreshStatus.setOnClickListener {
            scope.launch {
                showFeedback(null)
                val latest = engine.getLoginStatus(plugin.id)
                renderState(latest ?: PluginLoginStatus(loggedIn = false))
                onStatusChanged(latest)
            }
        }

        binding.btnLogout.setOnClickListener {
            scope.launch {
                engine.logout(plugin.id)
                val loggedOut = PluginLoginStatus(loggedIn = false)
                onStatusChanged(loggedOut)
                renderState(loggedOut)
                Toast.makeText(context, "已退出「${plugin.name}」账号", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnRefreshQr.setOnClickListener {
            startQrLoginFlow()
        }

        binding.btnSendCaptcha.setOnClickListener {
            val phone = binding.editPhone.text?.toString()?.trim().orEmpty()
            val code = binding.editCountryCode.text?.toString()?.trim().orEmpty().ifBlank { "86" }
            if (phone.isEmpty()) {
                showFeedback("请输入手机号")
                return@setOnClickListener
            }
            binding.btnSendCaptcha.isEnabled = false
            showFeedback(null)
            scope.launch {
                val res = engine.sendVerifyCode(plugin.id, phone, code)
                if (!dialog.isShowing) return@launch
                if (res.success) {
                    Toast.makeText(context, res.message ?: "验证码已发送", Toast.LENGTH_SHORT).show()
                    startCaptchaCountdown()
                } else {
                    binding.btnSendCaptcha.isEnabled = true
                    showFeedback(res.message ?: "发送验证码失败")
                }
            }
        }

        binding.btnCaptchaLogin.setOnClickListener {
            val phone = binding.editPhone.text?.toString()?.trim().orEmpty()
            val captcha = binding.editCaptcha.text?.toString()?.trim().orEmpty()
            val code = binding.editCountryCode.text?.toString()?.trim().orEmpty().ifBlank { "86" }
            if (phone.isEmpty() || captcha.isEmpty()) {
                showFeedback("请输入手机号和验证码")
                return@setOnClickListener
            }
            performActionLogin(binding.btnCaptchaLogin) {
                engine.loginByCaptcha(plugin.id, phone, captcha, code)
            }
        }

        binding.btnPasswordLogin.setOnClickListener {
            val account = binding.editAccount.text?.toString()?.trim().orEmpty()
            val password = binding.editPassword.text?.toString().orEmpty()
            if (account.isEmpty() || password.isEmpty()) {
                showFeedback("请输入账号和密码")
                return@setOnClickListener
            }
            performActionLogin(binding.btnPasswordLogin) {
                engine.loginByPassword(plugin.id, account, password)
            }
        }

        binding.btnCookieLogin.setOnClickListener {
            val cookie = binding.editCookie.text?.toString()?.trim().orEmpty()
            if (cookie.isEmpty()) {
                showFeedback("请粘贴 Cookie")
                return@setOnClickListener
            }
            performActionLogin(binding.btnCookieLogin) {
                engine.loginByCookie(plugin.id, cookie)
            }
        }
    }

    private fun performActionLogin(
        button: View,
        block: suspend () -> com.litho.cairn.data.model.PluginAuthResult
    ) {
        button.isEnabled = false
        showFeedback(null)
        scope.launch {
            try {
                val result = block()
                if (!dialog.isShowing) return@launch
                if (result.success) {
                    val status = result.status ?: engine.getLoginStatus(plugin.id)
                        ?: PluginLoginStatus(loggedIn = true)
                    onStatusChanged(status)
                    Toast.makeText(context, result.message ?: "登录成功", Toast.LENGTH_SHORT).show()
                    dialog.dismiss()
                } else {
                    showFeedback(result.message ?: "登录失败")
                }
            } finally {
                if (dialog.isShowing) button.isEnabled = true
            }
        }
    }

    private fun renderState(status: PluginLoginStatus) {
        showFeedback(null)
        if (status.loggedIn) {
            qrPollJob?.cancel()
            binding.panelLoggedIn.visibility = View.VISIBLE
            binding.panelLoginForms.visibility = View.GONE
            binding.textAccountName.text = status.nickname?.takeIf { it.isNotBlank() }
                ?: status.userId?.let { "账号 $it" }
                ?: "已登录"
            binding.textAccountSummary.text = status.summary?.takeIf { it.isNotBlank() }
                ?: "凭证有效，可直接使用插件在线资源"
        } else {
            binding.panelLoggedIn.visibility = View.GONE
            binding.panelLoginForms.visibility = View.VISIBLE
            val selectedTab = binding.tabLoginMethods.selectedTabPosition.takeIf { it >= 0 } ?: 0
            val method = activeMethods.getOrNull(selectedTab) ?: PluginLoginMethod.COOKIE
            switchMethodPanel(method)
        }
    }

    private fun switchMethodPanel(method: String) {
        showFeedback(null)
        binding.panelQr.visibility = if (method == PluginLoginMethod.QR) View.VISIBLE else View.GONE
        binding.panelCaptcha.visibility = if (method == PluginLoginMethod.CAPTCHA) View.VISIBLE else View.GONE
        binding.panelPassword.visibility = if (method == PluginLoginMethod.PASSWORD) View.VISIBLE else View.GONE
        binding.panelCookie.visibility = if (method == PluginLoginMethod.COOKIE) View.VISIBLE else View.GONE

        if (method == PluginLoginMethod.QR) {
            startQrLoginFlow()
        } else {
            qrPollJob?.cancel()
        }
    }

    private fun startQrLoginFlow() {
        qrPollJob?.cancel()
        binding.progressQr.visibility = View.VISIBLE
        binding.imageQrCode.setImageBitmap(null)
        binding.textQrStatus.text = "正在生成二维码…"

        qrPollJob = scope.launch {
            try {
                val qr = engine.createQrLogin(plugin.id)
                if (!isActive || !dialog.isShowing) return@launch
                if (qr == null) {
                    binding.progressQr.visibility = View.GONE
                    binding.textQrStatus.text = "生成二维码失败，请点击刷新重试"
                    return@launch
                }

                val bmp = withContext(Dispatchers.Default) {
                    decodeQrBitmap(qr.qrImageBase64, qr.qrUrl)
                }
                if (!isActive || !dialog.isShowing) return@launch
                binding.progressQr.visibility = View.GONE
                if (bmp == null) {
                    binding.textQrStatus.text = "无法渲染二维码，请点击刷新重试"
                    return@launch
                }
                binding.imageQrCode.setImageBitmap(bmp)
                binding.textQrStatus.text = "请使用对应客户端扫描二维码"

                while (isActive && dialog.isShowing) {
                    delay(QR_POLL_INTERVAL_MS)
                    val poll = engine.checkQrLoginStatus(plugin.id, qr.key)
                    if (!isActive || !dialog.isShowing) break
                    when (poll.status) {
                        PluginQrStatus.WAITING -> {
                            binding.textQrStatus.text = poll.message ?: "等待扫码…"
                        }
                        PluginQrStatus.SCANNED -> {
                            binding.textQrStatus.text = poll.message ?: "已扫码，请在手机端确认登录"
                        }
                        PluginQrStatus.CONFIRMED -> {
                            val finalStatus = poll.authStatus ?: engine.getLoginStatus(plugin.id)
                                ?: PluginLoginStatus(loggedIn = true)
                            onStatusChanged(finalStatus)
                            Toast.makeText(context, poll.message ?: "扫码登录成功", Toast.LENGTH_SHORT).show()
                            dialog.dismiss()
                            return@launch
                        }
                        PluginQrStatus.EXPIRED -> {
                            binding.textQrStatus.text = poll.message ?: "二维码已过期，请点击刷新"
                            return@launch
                        }
                        else -> {
                            binding.textQrStatus.text = poll.message ?: "扫码状态异常，请刷新重试"
                            return@launch
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (dialog.isShowing) {
                    binding.progressQr.visibility = View.GONE
                    binding.textQrStatus.text = t.message ?: "二维码请求失败"
                }
            }
        }
    }

    private fun startCaptchaCountdown() {
        countdownJob?.cancel()
        countdownJob = scope.launch {
            for (sec in 60 downTo 1) {
                if (!dialog.isShowing) return@launch
                binding.btnSendCaptcha.isEnabled = false
                binding.btnSendCaptcha.text = "${sec}s"
                delay(1_000L)
            }
            if (dialog.isShowing) {
                binding.btnSendCaptcha.isEnabled = true
                binding.btnSendCaptcha.text = "发送验证码"
            }
        }
    }

    private fun showFeedback(msg: String?) {
        if (msg.isNullOrBlank()) {
            binding.textAuthFeedback.visibility = View.GONE
        } else {
            binding.textAuthFeedback.text = msg
            binding.textAuthFeedback.visibility = View.VISIBLE
        }
    }

    private fun decodeQrBitmap(base64Img: String?, qrUrl: String?): Bitmap? {
        if (!base64Img.isNullOrBlank()) {
            val clean = base64Img.substringAfter("base64,", base64Img).trim()
            val bytes = runCatching { Base64.decode(clean, Base64.DEFAULT) }.getOrNull()
            if (bytes != null && bytes.isNotEmpty()) {
                val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                if (decoded != null) return decoded
            }
        }
        if (qrUrl.isNullOrBlank()) return null
        return runCatching {
            val hints = mapOf(EncodeHintType.MARGIN to 1)
            val matrix = QRCodeWriter().encode(qrUrl, BarcodeFormat.QR_CODE, QR_SIZE_PX, QR_SIZE_PX, hints)
            val pixels = IntArray(QR_SIZE_PX * QR_SIZE_PX)
            for (y in 0 until QR_SIZE_PX) {
                val offset = y * QR_SIZE_PX
                for (x in 0 until QR_SIZE_PX) {
                    pixels[offset + x] = if (matrix.get(x, y)) Color.BLACK else Color.WHITE
                }
            }
            Bitmap.createBitmap(pixels, QR_SIZE_PX, QR_SIZE_PX, Bitmap.Config.RGB_565)
        }.getOrNull()
    }

    companion object {
        private const val QR_POLL_INTERVAL_MS = 2_000L
        private const val QR_SIZE_PX = 420
    }
}
