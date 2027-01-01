package com.mehebub.remotehost

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * CTH Host v1.1.0 — minimal host-only companion for CTH Remote Support.
 *
 * Deliberately almost empty: a clean light screen with the app title,
 * a small status indicator and one Start/Stop button. Pairing code/PIN
 * are preset defaults inside the app (see HostConfig) and are never
 * shown. On open the app asks for all permissions; once the core
 * permissions are granted the Host auto-starts (Android's screen-share
 * consent dialog still appears — that is an Android rule).
 *
 * Nothing is covert: the launcher icon, the foreground-service
 * notification with Stop, and Android's screen-share/camera indicators
 * always stay visible. Long-press the logo/title for hidden settings.
 * Developer: MEHEBUB HASAN SHIMUL
 */
class MainActivity : Activity() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val client = OkHttpClient.Builder()
        .connectTimeout(70, TimeUnit.SECONDS)
        .readTimeout(70, TimeUnit.SECONDS)
        .build()

    private lateinit var statusDot: TextView
    private lateinit var statusText: TextView
    private lateinit var mainButton: Button
    private var permissionRows: MutableList<Pair<TextView, () -> Boolean>>? = null
    private var pendingUpdateDownloadId = -1L

    private var created = false
    private var checklistShowing = false
    private var autoStartTried = false
    private var stoppedManually = false
    private var consentDenied = false

    private val downloadReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L)
            if (id == pendingUpdateDownloadId && id != -1L) installDownloadedApk(id)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        HostService.statusListener = { text -> runOnUiThread { setStatus(text) } }
        HostService.fileOfferListener = { name, size ->
            runOnUiThread { showFileOfferDialog(name, size) }
        }
        HostService.approvalListener = { name ->
            runOnUiThread { showApprovalDialog(name) }
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(
                    downloadReceiver,
                    IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE),
                    Context.RECEIVER_EXPORTED
                )
            } else {
                registerReceiver(
                    downloadReceiver,
                    IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE)
                )
            }
        } catch (e: Exception) { /* ignore */ }
        created = true
        // Personalized APK: config embedded in the APK itself is
        // applied in the background — install + big Start button only.
        val embeddedName = EmbeddedConfig.applyIfPresent(this)
        if (embeddedName != null) {
            Toast.makeText(this, t("সেটআপ হয়ে গেছে: $embeddedName", "Setup done: $embeddedName"), Toast.LENGTH_LONG).show()
            setStatus(t("সেটআপ হয়েছে: $embeddedName", "Set up: $embeddedName"))
        }
        val invited = handleInviteIntent(intent)
        if (invited) {
            // Invite setup just saved name/code/PIN; normal permission
            // + consent flow below still applies, nothing auto-hidden.
            if (!corePermissionsGranted()) {
                mainHandler.postDelayed({ showPermissionChecklist() }, 900L)
            }
        } else if (maybeGrantConsent(intent)) {
            // Notification tap after reboot: consent re-ask handled there.
        } else if (!corePermissionsGranted()) {
            // On open: ask for ALL permissions first.
            mainHandler.postDelayed({ showPermissionChecklist() }, 500L)
        } else {
            // Permissions already granted: auto-start.
            mainHandler.postDelayed({ maybeAutoStart() }, 600L)
        }
        checkForUpdate(manual = false)
    }

    override fun onResume() {
        super.onResume()
        if (!created) return
        refreshPermissionRows()
        refreshMainButton()
        // Returned from a Settings page with permissions now granted:
        // auto-start (unless the checklist is still open — its dismiss
        // handler covers that path).
        if (!checklistShowing) maybeAutoStart()
    }

    override fun onStop() {
        super.onStop()
        // Next time the app is opened it may auto-start again
        // (consent-denied and manual-stop flags still guard loops).
        if (!HostService.isRunning) autoStartTried = false
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (!handleInviteIntent(intent)) maybeGrantConsent(intent)
    }

    /**
     * Invite setup link: cthhost://invite?code=123456789&pin=1234&name=...
     * Saves device name/code/PIN once (same prefs the hidden settings
     * use) and tells the owner visibly. Does not start anything by
     * itself: Start button, screen consent, foreground notification
     * with Stop all stay exactly as before.
     */
    private fun handleInviteIntent(intent: Intent?): Boolean {
        val data = intent?.data ?: return false
        if (data.scheme != "cthhost" || data.host != "invite") return false
        val code = data.getQueryParameter("code").orEmpty().trim()
        val pin = data.getQueryParameter("pin").orEmpty().trim()
        val name = data.getQueryParameter("name").orEmpty().trim().take(40)
        if (code.length !in 6..9 || !code.all { it.isDigit() }
            || pin.length != 4 || !pin.all { it.isDigit() }) {
            Toast.makeText(this, t("সেটআপ লিংকটা ঠিক নেই।", "Setup link is not valid."), Toast.LENGTH_LONG).show()
            return true
        }
        prefs().edit()
            .putString("code", code)
            .putString("password", pin)
            .putString("device_name", name)
            .apply()
        val shown = if (name.isNotEmpty()) name else t("এই ফোন", "this phone")
        // Elderly-simple: link work is all background, no dialog/buttons.
        Toast.makeText(this, t("সেটআপ হয়ে গেছে: $shown", "Setup done: $shown"), Toast.LENGTH_LONG).show()
        setStatus(t("সেটআপ হয়েছে: $shown", "Set up: $shown"))
        return true
    }

    override fun onDestroy() {
        HostService.statusListener = null
        HostService.fileOfferListener = null
        HostService.approvalListener = null
        try { unregisterReceiver(downloadReceiver) } catch (e: Exception) { /* ignore */ }
        super.onDestroy()
    }

    /** Notification tap after reboot: re-ask screen consent once. */
    private fun maybeGrantConsent(intent: Intent?): Boolean {
        if (intent?.getBooleanExtra("grant_consent", false) == true &&
            prefs().getBoolean("host_enabled", false)
        ) {
            intent.removeExtra("grant_consent")
            stoppedManually = false
            consentDenied = false
            autoStartTried = true
            mainHandler.postDelayed({ startHost() }, 400L)
            return true
        }
        return false
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private fun prefs() = getSharedPreferences("settings", Context.MODE_PRIVATE)
    private fun lang(): String = prefs().getString("lang", "bn") ?: "bn"
    private fun t(bn: String, en: String): String = if (lang() == "en") en else bn
    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private val ink: Int get() = Color.parseColor("#1B2A22")
    private val muted: Int get() = Color.parseColor("#6B7A70")
    private val accent: Int get() = Color.parseColor("#0E9F6E")

    private fun label(text: String, size: Float = 15f, bold: Boolean = false): TextView =
        TextView(this).apply {
            this.text = text
            textSize = size
            setTextColor(ink)
            if (bold) setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(8), 0, dp(4))
        }

    private fun smallLabel(text: String): TextView = label(text, 13f).apply {
        setTextColor(muted)
    }

    private fun button(text: String, primary: Boolean = false, onClick: () -> Unit): Button =
        Button(this).apply {
            this.text = text
            isAllCaps = false
            background = GradientDrawable().apply {
                setColor(if (primary) accent else Color.parseColor("#E7EFEA"))
                cornerRadius = dp(14).toFloat()
            }
            setTextColor(if (primary) Color.WHITE else ink)
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                setMargins(0, dp(4), 0, dp(4))
            }
            setOnClickListener { onClick() }
        }

    private fun rowButton(text: String, onClick: () -> Unit): Button =
        button(text, false, onClick).apply {
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply {
                setMargins(dp(2), dp(3), dp(2), dp(3))
            }
            textSize = 13f
        }

    private fun buttonRow(vararg buttons: Button): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            for (b in buttons) addView(b)
        }

    private fun switchRow(text: String, initial: Boolean, onChange: (Boolean) -> Unit): Switch =
        Switch(this).apply {
            this.text = text
            isChecked = initial
            setTextColor(ink)
            setPadding(0, dp(6), 0, dp(6))
            setOnCheckedChangeListener { _, checked -> onChange(checked) }
        }

    // ------------------------------------------------------------------
    // UI — minimal light screen: title, status, one button, credit
    // ------------------------------------------------------------------

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(28), dp(48), dp(28), dp(28))
            setBackgroundColor(Color.parseColor("#F7F9F7"))
        }

        val logo = ImageView(this).apply {
            setImageResource(R.drawable.logo_badge)
            contentDescription = "CTH Host"
            layoutParams = LinearLayout.LayoutParams(dp(84), dp(84))
            setOnLongClickListener { showHiddenSettings(); true }
        }
        root.addView(logo)

        val title = label(t("সাহায্য", "Help"), 34f, true).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(14), 0, 0)
            setOnLongClickListener { showHiddenSettings(); true }
        }
        root.addView(title)

        // Small status indicator: dot + one short line.
        val statusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(18), 0, dp(6))
        }
        statusDot = TextView(this).apply {
            text = "●"
            textSize = 16f
            setTextColor(muted)
            setPadding(0, 0, dp(8), 0)
        }
        statusText = label(t("বন্ধ", "Stopped"), 17f, true).apply {
            setPadding(0, 0, 0, 0)
        }
        statusRow.addView(statusDot)
        statusRow.addView(statusText)
        root.addView(statusRow)

        // The only button.
        mainButton = button("", true) { onMainButton() }.apply {
            textSize = 26f
            setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(-1, dp(96)).apply {
                setMargins(0, dp(28), 0, dp(8))
            }
        }
        root.addView(mainButton)

        // Spacer + small credit pinned near the bottom.
        root.addView(LinearLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
        })
        root.addView(smallLabel("CTH Host v1.2.1 • MEHEBUB HASAN SHIMUL").apply {
            gravity = Gravity.CENTER
        })

        setContentView(root)
        refreshMainButton()
        if (HostService.isRunning) setStatus("Host running")
    }

    private fun setStatus(text: String) {
        if (!::statusText.isInitialized) return
        val (short, color) = when {
            text.contains("Controller connected") || text.contains("Controller approved") ->
                t("কানেক্ট হয়েছে", "Connected") to accent
            text.contains("জাগছে") ->
                t("সার্ভার জাগছে…", "Waking server…") to Color.parseColor("#D97706")
            text.contains("Waiting") || text.contains("waiting") || text.contains("online") ||
                text.contains("অপেক্ষায়") || text.contains("আবার কানেক্ট") ||
                text.contains("কেটে গেছে") ->
                t("অপেক্ষা করছে…", "Waiting…") to Color.parseColor("#D97706")
            text.contains("stopped") || text.contains("বন্ধ") ->
                t("বন্ধ", "Stopped") to muted
            text.contains("permission") || text.contains("Permission") ||
                text.contains("অনুমতি") ->
                t("অনুমতি বাকি", "Permission needed") to Color.parseColor("#D97706")
            HostService.isRunning ->
                t("চলছে", "Running") to accent
            else -> text.take(40) to muted
        }
        statusText.text = short
        statusDot.setTextColor(color)
        refreshMainButton()
    }

    private fun refreshMainButton() {
        if (!::mainButton.isInitialized) return
        val running = HostService.isRunning
        mainButton.text = when {
            running -> t("■ বন্ধ করুন", "■ Stop")
            consentDenied -> t("আবার চেষ্টা করুন", "Try again")
            else -> t("▶ শুরু করুন", "▶ Start")
        }
        (mainButton.background as? GradientDrawable)?.setColor(
            if (running) Color.parseColor("#DC2626") else accent
        )
        mainButton.setTextColor(Color.WHITE)
    }

    private fun onMainButton() {
        if (HostService.isRunning) {
            stoppedManually = true
            prefs().edit().putBoolean("host_enabled", false).apply()
            HostService.stop(this)
            setStatus("Host stopped.")
            mainHandler.postDelayed({ refreshMainButton() }, 600L)
        } else if (!corePermissionsGranted()) {
            showPermissionChecklist()
        } else {
            stoppedManually = false
            consentDenied = false
            autoStartTried = true
            startHost()
        }
    }

    // ------------------------------------------------------------------
    // Auto-start + host start (screen consent at start — Android rule)
    // ------------------------------------------------------------------

    /** Core = notifications + accessibility. Camera / notification
     *  access / battery / install / autostart stay optional so the
     *  auto-start is never blocked by an unverifiable item. */
    private fun corePermissionsGranted(): Boolean =
        notificationGranted() && RemoteAccessibilityService.isEnabled()

    private fun maybeAutoStart() {
        if (!created || HostService.isRunning || stoppedManually ||
            consentDenied || autoStartTried
        ) return
        if (!corePermissionsGranted()) return
        autoStartTried = true
        startHost()
    }

    private fun startHost() {
        val manager = getSystemService(MediaProjectionManager::class.java)
        @Suppress("DEPRECATION")
        startActivityForResult(manager.createScreenCaptureIntent(), REQUEST_CAPTURE)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_CAPTURE) return
        if (resultCode != RESULT_OK || data == null) {
            // Consent denied: no loop, one retry button.
            consentDenied = true
            setStatus(t("অনুমতি দেওয়া হয়নি", "Consent not granted"))
            refreshMainButton()
            return
        }
        consentDenied = false
        val p = prefs()
        HostService.start(
            context = this,
            resultCode = resultCode,
            data = data,
            serverUrl = HostService.SERVER_URL,
            code = HostConfig.code(this),
            password = HostConfig.pin(this),
            fps = p.getInt("fps", 8),
            quality = p.getInt("quality", 35),
            maxWidth = p.getInt("max_width", 640),
            reconnectSec = 1,
            keepAwake = true
        )
        p.edit().putBoolean("host_enabled", true).apply()
        setStatus("Host running")
        refreshMainButton()
        // App UI goes to Home; session stays visible in the notification.
        mainHandler.postDelayed({
            val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            home.flags = Intent.FLAG_ACTIVITY_NEW_TASK
            try { startActivity(home) } catch (e: Exception) { moveTaskToBack(true) }
        }, 800L)
    }

    private fun showFileOfferDialog(name: String, size: Long) {
        AlertDialog.Builder(this)
            .setTitle(t("ফাইল আসছে", "Incoming file"))
            .setMessage("$name (${size / 1024} KB)\n" +
                t("Accept করলে Downloads-এ সেভ হবে।", "Accept to save to Downloads."))
            .setPositiveButton("Accept") { _, _ -> HostService.instance?.acceptIncomingFile() }
            .setNegativeButton("Reject") { _, _ -> HostService.instance?.rejectIncomingFile() }
            .show()
    }

    private fun showApprovalDialog(controllerName: String) {
        AlertDialog.Builder(this)
            .setTitle(t("🛡 কানেকশনের অনুমতি", "🛡 Connection approval"))
            .setMessage(t(
                "‘$controllerName’ এই ফোনে কানেক্ট হতে চায়। অনুমতি দিলে সে স্ক্রিন দেখতে ও কন্ট্রোল করতে পারবে।",
                "‘$controllerName’ wants to connect to this phone. If approved, they can view and control the screen."
            ))
            .setPositiveButton(t("✅ অনুমতি দিন", "✅ Approve")) { _, _ ->
                HostService.instance?.approveController()
            }
            .setNegativeButton(t("❌ না", "❌ Reject")) { _, _ ->
                HostService.instance?.rejectController()
            }
            .show()
    }

    // ------------------------------------------------------------------
    // Hidden settings (long-press logo/title)
    // ------------------------------------------------------------------

    private fun showHiddenSettings() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        container.addView(smallLabel(t(
            "কোড/PIN স্ক্রিনে দেখানো হয় না। বদলাতে চাইলে নতুনটা লিখে সেভ করুন " +
                "(খালি রাখলে আগেরটাই থাকবে)। চলমান থাকলে পরের Start থেকে চালু হবে।",
            "Code/PIN are never shown. Type new ones to change them " +
                "(blank keeps current). Applies on next Start if running."
        )))
        val codeInput = EditText(this).apply {
            hint = t("নতুন কোড (৬ সংখ্যা)", "New code (6 digits)")
            inputType = InputType.TYPE_CLASS_NUMBER
            setTextColor(ink)
        }
        val pinInput = EditText(this).apply {
            hint = t("নতুন PIN (৪ সংখ্যা)", "New PIN (4 digits)")
            inputType = InputType.TYPE_CLASS_NUMBER or
                InputType.TYPE_NUMBER_VARIATION_PASSWORD
            setTextColor(ink)
        }
        container.addView(codeInput)
        container.addView(pinInput)
        container.addView(button(t("কোড/PIN সেভ করুন", "Save code/PIN"), true) {
            saveCodePin(codeInput.text.toString().trim(), pinInput.text.toString().trim())
        })

        val presetName = prefs().getString("preset", "Turbo") ?: "Turbo"
        container.addView(label(
            t("⚡ Quality: $presetName", "⚡ Quality: $presetName"), 15f, true))
        container.addView(buttonRow(
            rowButton("🚀 Turbo") { setPreset(8, 35, 640, "Turbo") },
            rowButton("⚖ Balanced") { setPreset(10, 45, 720, "Balanced") },
            rowButton("🖥 HD") { setPreset(12, 60, 960, "HD") }
        ))
        container.addView(switchRow(
            t("ফোন চালু হলে নিজে কানেক্ট হবে", "Auto-connect after phone restart"),
            prefs().getBoolean("boot_auto_connect", true)
        ) { prefs().edit().putBoolean("boot_auto_connect", it).apply() })
        container.addView(switchRow(
            t("নোটিফিকেশন অন্য ফোনে পাঠাও", "Forward notifications to controller"),
            prefs().getBoolean("forward_notifications", false)
        ) { prefs().edit().putBoolean("forward_notifications", it).apply() })
        container.addView(button(t(
            "🔐 সব Permission চেক করুন", "🔐 Check all permissions"
        )) { showPermissionChecklist() })
        container.addView(buttonRow(
            rowButton(t("🔄 আপডেট চেক", "🔄 Check update")) { checkForUpdate(manual = true) },
            rowButton(if (lang() == "en") "🌐 বাংলা" else "🌐 English") {
                prefs().edit().putString("lang", if (lang() == "en") "bn" else "en").apply()
                recreate()
            }
        ))

        AlertDialog.Builder(this)
            .setTitle(t("সেটিংস", "Settings"))
            .setView(ScrollView(this).apply { addView(container) })
            .setPositiveButton(t("বন্ধ", "Close"), null)
            .show()
    }

    private fun saveCodePin(newCode: String, newPin: String) {
        val codeOk = newCode.isEmpty() ||
            (newCode.length in 6..9 && newCode.all { it.isDigit() })
        val pinOk = newPin.isEmpty() ||
            (newPin.length == 4 && newPin.all { it.isDigit() })
        if (!codeOk || !pinOk) {
            setStatus(t("কোড ৬ / PIN ৪ সংখ্যার হতে হবে", "Code 6 / PIN 4 digits"))
            return
        }
        val edit = prefs().edit()
        if (newCode.isNotEmpty()) edit.putString("code", newCode)
        if (newPin.isNotEmpty()) edit.putString("password", newPin)
        edit.apply()
        val msg = if (HostService.isRunning) t(
            "সেভ হয়েছে — পরের Start থেকে চালু হবে", "Saved — applies on next Start")
        else t("সেভ হয়েছে", "Saved")
        setStatus(msg)
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun setPreset(fps: Int, quality: Int, maxWidth: Int, name: String) {
        prefs().edit()
            .putInt("fps", fps).putInt("quality", quality).putInt("max_width", maxWidth)
            .putString("preset", name)
            .apply()
        setStatus("Quality: $name")
    }

    // ------------------------------------------------------------------
    // Permission setup (on open until core granted + hidden re-open)
    // ------------------------------------------------------------------

    private fun notificationGranted(): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    private fun cameraGranted(): Boolean =
        checkSelfPermission(Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    private fun notificationAccessGranted(): Boolean {
        val listeners = Settings.Secure.getString(
            contentResolver, "enabled_notification_listeners") ?: ""
        return listeners.contains(packageName)
    }

    private fun batteryUnrestricted(): Boolean =
        getSystemService(PowerManager::class.java)
            .isIgnoringBatteryOptimizations(packageName)

    private fun installAppsGranted(): Boolean =
        Build.VERSION.SDK_INT < 26 || packageManager.canRequestPackageInstalls()

    private fun refreshPermissionRows() {
        val rows = permissionRows ?: return
        for ((view, check) in rows) {
            val ok = try { check() } catch (e: Exception) { false }
            val base = view.tag as? String ?: view.text.toString()
            view.text = (if (ok) "✅ " else "❌ ") + base
        }
    }

    /**
     * Checklist of every permission. Runtime ones (notifications,
     * camera) are requested by popup; special-access ones Android only
     * grants from Settings, so each row opens the right page and status
     * refreshes on return. When the core permissions are granted and
     * the checklist closes, the Host auto-starts. Screen-share consent
     * is per-session (Android rule), asked at auto-start.
     */
    private fun showPermissionChecklist() {
        if (checklistShowing) return
        checklistShowing = true
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(8), dp(18), dp(8))
        }
        container.addView(smallLabel(t(
            "সব permission দিয়ে দিলে Host নিজে চালু হয়ে যাবে। " +
                "স্ক্রিন শেয়ারের অনুমতি Android-এর নিয়মে চালুর সময় চাইবে।",
            "Once permissions are granted the Host starts by itself. " +
                "Screen-share consent is asked at start (Android rule)."
        )))
        val rows = mutableListOf<Pair<TextView, () -> Boolean>>()
        fun row(labelText: String, check: () -> Boolean, action: () -> Unit) {
            val view = label(labelText, 15f).apply {
                tag = labelText
                setPadding(dp(6), dp(10), dp(6), dp(10))
                setOnClickListener { action() }
            }
            rows.add(view to check)
            container.addView(view)
        }
        row(t("নোটিফিকেশন (session চলার খবর দেখাতে)", "Notifications (session status)"),
            { notificationGranted() }) { requestNotificationPermission() }
        row(t("ক্যামেরা (Controller থেকে ক্যামেরা দেখতে)", "Camera (controller camera view)"),
            { cameraGranted() }) { requestCameraPermission() }
        row(t("Accessibility — CTH Host Control ON করুন (কন্ট্রোলের জন্য)",
            "Accessibility — turn ON CTH Host Control (for control)"),
            { RemoteAccessibilityService.isEnabled() }) {
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } catch (e: Exception) { openAppSettings() }
        }
        row(t("Notification access (নোটিফিকেশন পাঠাতে চাইলে)",
            "Notification access (to forward notifications)"),
            { notificationAccessGranted() }) { openNotificationAccess() }
        row(t("Battery Unrestricted (পেছনে চলতে)", "Battery Unrestricted (run in background)"),
            { batteryUnrestricted() }) { requestBatteryUnrestricted() }
        row(t("অজানা অ্যাপ ইনস্টল (অ্যাপের ভেতর আপডেটের জন্য)",
            "Install unknown apps (for in-app updates)"),
            { installAppsGranted() }) {
            try {
                if (Build.VERSION.SDK_INT >= 26) {
                    startActivity(Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:$packageName")))
                } else openAppSettings()
            } catch (e: Exception) { openAppSettings() }
        }
        row(t("MIUI Autostart ON করুন (Xiaomi ফোনে; অ্যাপ থেকে যাচাই হয় না)",
            "MIUI Autostart ON (Xiaomi; cannot be verified from app)"),
            { false }) { openAutostartSettings() }
        permissionRows = rows
        AlertDialog.Builder(this)
            .setTitle(t("🔐 সব Permission সেটআপ", "🔐 Permission setup"))
            .setView(ScrollView(this).apply { addView(container) })
            .setPositiveButton(t("সব permission দিন", "Grant all")) { _, _ ->
                val wanted = mutableListOf<String>()
                if (!notificationGranted() && Build.VERSION.SDK_INT >= 33) {
                    wanted.add(Manifest.permission.POST_NOTIFICATIONS)
                }
                if (!cameraGranted()) wanted.add(Manifest.permission.CAMERA)
                if (wanted.isNotEmpty()) {
                    requestPermissions(wanted.toTypedArray(), 9)
                }
                prefs().edit().putBoolean("perm_setup_seen", true).apply()
            }
            .setNegativeButton(t("পরে করবো", "Later")) { _, _ ->
                prefs().edit().putBoolean("perm_setup_seen", true).apply()
            }
            .setOnDismissListener {
                checklistShowing = false
                prefs().edit().putBoolean("perm_setup_seen", true).apply()
                refreshPermissionRows()
                // Permissions granted -> auto-start right away.
                maybeAutoStart()
                if (!HostService.isRunning && !corePermissionsGranted()) {
                    setStatus(t("অনুমতি বাকি", "Permission needed"))
                }
            }
            .create()
            .show()
        refreshPermissionRows()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refreshPermissionRows()
        if (!checklistShowing) maybeAutoStart()
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 7)
        }
    }

    private fun requestCameraPermission() {
        if (cameraGranted()) {
            setStatus(t("ক্যামেরা অনুমতি আছে", "Camera permission granted"))
            return
        }
        requestPermissions(arrayOf(Manifest.permission.CAMERA), 8)
    }

    private fun openNotificationAccess() {
        try {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        } catch (e: Exception) {
            setStatus(t("খোলা যায়নি", "Could not open"))
        }
    }

    private fun requestBatteryUnrestricted() {
        if (batteryUnrestricted()) return
        try {
            startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName"))
            )
        } catch (e: Exception) { openAppSettings() }
    }

    private fun openAutostartSettings() {
        val miuiIntent = Intent().apply {
            component = ComponentName(
                "com.miui.securitycenter",
                "com.miui.permcenter.autostart.AutoStartManagementActivity"
            )
        }
        try {
            startActivity(miuiIntent)
        } catch (e: Exception) {
            openAppSettings()
        }
    }

    private fun openAppSettings() {
        startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:$packageName"))
        )
    }

    // ------------------------------------------------------------------
    // In-app update (own repo: cth-remote-host)
    // ------------------------------------------------------------------

    private fun currentVersionCode(): Long = try {
        val info = packageManager.getPackageInfo(packageName, 0)
        if (Build.VERSION.SDK_INT >= 28) info.longVersionCode
        else @Suppress("DEPRECATION") info.versionCode.toLong()
    } catch (e: Exception) {
        1L
    }

    private fun currentVersionName(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "1.1.0"
    } catch (e: Exception) {
        "1.1.0"
    }

    private fun checkForUpdate(manual: Boolean) {
        val p = prefs()
        val now = System.currentTimeMillis()
        if (!manual && now - p.getLong("last_update_check", 0L) < 6 * 60 * 60 * 1000L) return
        p.edit().putLong("last_update_check", now).apply()
        if (manual) setStatus(t("আপডেট চেক হচ্ছে…", "Checking for update…"))
        Thread {
            try {
                val request = Request.Builder().url(UPDATE_VERSION_URL).build()
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) throw Exception("http " + response.code)
                    val body = response.body?.string() ?: throw Exception("empty")
                    val json = JSONObject(body)
                    val remoteCode = json.optLong("versionCode", 0L)
                    val remoteName = json.optString("versionName", "")
                    val apkUrl = json.optString("apkUrl", "")
                    val notes = json.optString("notes", "")
                    runOnUiThread {
                        if (remoteCode > currentVersionCode() &&
                            apkUrl.startsWith("https://")
                        ) {
                            AlertDialog.Builder(this)
                                .setTitle(t("🔄 নতুন আপডেট: v$remoteName",
                                    "🔄 Update available: v$remoteName"))
                                .setMessage(
                                    t("বর্তমান ভার্সন: v${currentVersionName()}\n\n",
                                        "Current version: v${currentVersionName()}\n\n") + notes
                                )
                                .setPositiveButton(t("এখনই আপডেট", "Update now")) { _, _ ->
                                    downloadUpdate(apkUrl, remoteName)
                                }
                                .setNegativeButton(t("পরে", "Later"), null)
                                .show()
                        } else if (manual) {
                            setStatus(t("আপ-টু-ডেট আছে", "Up to date"))
                        }
                    }
                }
            } catch (e: Exception) {
                if (manual) runOnUiThread {
                    setStatus(t("আপডেট চেক হয়নি", "Update check failed"))
                }
            }
        }.apply { isDaemon = true; start() }
    }

    private fun downloadUpdate(apkUrl: String, versionName: String) {
        if (Build.VERSION.SDK_INT >= 26 && !packageManager.canRequestPackageInstalls()) {
            AlertDialog.Builder(this)
                .setTitle(t("ইনস্টলের অনুমতি লাগবে", "Install permission needed"))
                .setMessage(t(
                    "আপডেট ইনস্টল করতে Android-এ ‘এই অ্যাপ থেকে ইনস্টল’ অনুমতি দিন, তারপর আবার আপডেট চেক করুন।",
                    "Allow installs from this app in Android settings, then check for update again."
                ))
                .setPositiveButton(t("সেটিংস খুলুন", "Open settings")) { _, _ ->
                    try {
                        startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:$packageName")))
                    } catch (e: Exception) { openAppSettings() }
                }
                .setNegativeButton(t("বন্ধ", "Close"), null)
                .show()
            return
        }
        try {
            val manager = getSystemService(DownloadManager::class.java)
            val request = DownloadManager.Request(Uri.parse(apkUrl))
                .setTitle("CTH Host v$versionName")
                .setDescription(t("আপডেট ডাউনলোড হচ্ছে…", "Downloading update…"))
                .setNotificationVisibility(
                    DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalPublicDir(
                    Environment.DIRECTORY_DOWNLOADS, "cth-host-update.apk")
                .setMimeType("application/vnd.android.package-archive")
            pendingUpdateDownloadId = manager.enqueue(request)
            setStatus(t("আপডেট ডাউনলোড হচ্ছে…", "Downloading update…"))
        } catch (e: Exception) {
            setStatus(t("ডাউনলোড শুরু হয়নি", "Download could not start"))
        }
    }

    private fun installDownloadedApk(downloadId: Long) {
        try {
            val manager = getSystemService(DownloadManager::class.java)
            val uri = manager.getUriForDownloadedFile(downloadId) ?: return
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        } catch (e: Exception) {
            setStatus(t("ইনস্টল খোলা যায়নি", "Could not open installer"))
        }
    }

    companion object {
        private const val REQUEST_CAPTURE = 42
        private const val UPDATE_VERSION_URL =
            "https://raw.githubusercontent.com/mehebubhasanshimul/cth-remote-host/main/version.json"
    }
}
