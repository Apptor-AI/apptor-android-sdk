package com.apptorai.push.sample

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import com.apptorai.push.Apptor
import com.onesignal.OneSignal

class MainActivity : Activity() {
    private lateinit var prefs: SamplePrefs
    private lateinit var status: TextView
    private lateinit var appKey: EditText
    private lateinit var baseUrl: EditText
    private lateinit var customer: EditText
    private lateinit var oneSignalId: EditText
    private lateinit var installationId: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = SamplePrefs(this)
        setContentView(buildUi())
        askForNotificationPermission()
        if (!SampleApplication.firebaseConfigured(application)) {
            say("Firebase is not configured: add sample/google-services.json and rebuild to receive pushes.")
        }
        // Only on a fresh launch: a recreate (rotation) re-delivers the same intent.
        if (savedInstanceState == null) routeTap(intent)
    }

    override fun onResume() {
        super.onResume()
        showInstallationId()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        routeTap(intent)
    }

    /** True once per tap. A true result does not make the link trusted: it is validated here. */
    private fun routeTap(intent: Intent) {
        if (!Apptor.handleNotificationIntent(intent)) return
        val link = intent.data
        if (link == null) {
            say("Opened from an Apptor notification (no link).")
        } else if (isSafeLink(link)) {
            say("Opened from an Apptor notification; would route to $link")
        } else {
            say("Opened from an Apptor notification; ignored an unexpected link ($link).")
        }
    }

    /** The app's own routing rule; a real app checks its own scheme, hosts and paths. */
    private fun isSafeLink(uri: Uri): Boolean =
        uri.scheme == "https" && uri.host?.let { it == "example.com" || it.endsWith(".example.com") } == true

    private fun askForNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        Apptor.refreshPermission() // registers the new answer now, not on the next resume
    }

    private fun initialize() {
        prefs.appKey = appKey.text.toString().trim()
        prefs.baseUrl = baseUrl.text.toString().trim()
        prefs.customerId = customer.text.toString().trim()
        prefs.oneSignalAppId = oneSignalId.text.toString().trim()
        if (prefs.appKey.isEmpty()) return say("Enter an app key first.")
        SampleApplication.startApptor(application, prefs)
        if (prefs.oneSignalAppId.isNotEmpty()) SampleApplication.startOneSignal(application, prefs.oneSignalAppId)
        showInstallationId()
        say("Apptor initialized (only the first initialize per process counts; restart the app to change the key).")
    }

    private fun setCustomer() {
        prefs.customerId = customer.text.toString().trim()
        if (prefs.customerId.isEmpty()) return say("Enter a customer id first.")
        Apptor.setCustomer(prefs.customerId)
        runCatching { OneSignal.login(prefs.customerId) }
        say("Customer set to ${prefs.customerId}.")
    }

    private fun logout() {
        prefs.customerId = ""
        customer.setText("")
        Apptor.logout()
        runCatching { OneSignal.logout() }
        say("Logged out. The device stays registered; its consent is kept.")
    }

    /** The id a test push is sent to (the same one the SDK registers with). */
    private fun showInstallationId() {
        installationId.text = "Installation id: ${Apptor.installationId() ?: "(not initialized)"}"
    }

    private fun copyInstallationId() {
        val id = Apptor.installationId() ?: return say("Initialize first: there is no installation id yet.")
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Apptor installation id", id))
        say("Installation id copied.")
    }

    private fun say(text: String) {
        status.text = text
    }

    private fun buildUi(): ScrollView {
        val pad = (16 * resources.displayMetrics.density).toInt()
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        fun field(hint: String, value: String) = EditText(this).apply {
            this.hint = hint
            setText(value)
            setSingleLine()
            column.addView(this, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        fun button(label: String, onClick: () -> Unit) = Button(this).apply {
            text = label
            setOnClickListener { onClick() }
            column.addView(this, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        appKey = field("Apptor app key", prefs.appKey)
        baseUrl = field("Push API base URL (empty: the public gateway)", prefs.baseUrl)
        customer = field("Customer id", prefs.customerId)
        oneSignalId = field("OneSignal app id (optional)", prefs.oneSignalAppId)
        button("Initialize") { initialize() }
        button("Set customer") { setCustomer() }
        button("Logout") { logout() }
        Switch(this).apply {
            text = "Push consent"
            isChecked = prefs.consent
            setOnCheckedChangeListener { _, on ->
                prefs.consent = on
                Apptor.setPushConsent(on)
            }
            column.addView(this, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        installationId = TextView(this).apply {
            setTextIsSelectable(true)
            setPadding(0, pad, 0, 0)
            column.addView(this, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        button("Copy installation id") { copyInstallationId() }
        status = TextView(this).apply {
            setPadding(0, pad, 0, 0)
            column.addView(this, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        return ScrollView(this).apply { addView(column) }
    }
}
