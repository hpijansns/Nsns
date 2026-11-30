package com.remotescreen.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID

class MainActivity : AppCompatActivity() {
    private lateinit var status: TextView
    private lateinit var codeView: TextView
    private lateinit var qrView: ImageView
    private lateinit var startBtn: Button
    private lateinit var stopBtn: Button
    private lateinit var alias: EditText

    private val captureLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == RESULT_OK && r.data != null) beginSession(r.resultCode, r.data!!)
        else Toast.makeText(this, "Screen capture permission denied", Toast.LENGTH_SHORT).show()
    }
    private val notifLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        if (Build.VERSION.SDK_INT >= 33) notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        val d = resources.displayMetrics.density
        fun dp(x: Int) = (x * d).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.parseColor("#0d1117")); setPadding(dp(20), dp(40), dp(20), dp(20))
        }
        fun tv(t: String, size: Float, color: String) = TextView(this).apply { text = t; textSize = size; setTextColor(Color.parseColor(color)) }
        root.addView(tv("RemoteScreen Host", 24f, "#f0f6fc"))
        status = tv("STANDBY", 13f, "#8b949e"); root.addView(status)
        root.addView(tv("\nExplicit Consent: Sharing shuru karne par aapki poori screen (messages, notifications, apps) paired viewer ko dikhegi. Stop dabate hi sharing band ho jayegi.\n", 13f, "#d29922"))
        alias = EditText(this).apply { setText("Phone-A"); setTextColor(Color.WHITE); setHintTextColor(Color.GRAY) }
        root.addView(alias)
        startBtn = Button(this).apply { text = "Generate Session & Share" }
        stopBtn = Button(this).apply { text = "Stop Sharing"; visibility = android.view.View.GONE }
        root.addView(startBtn); root.addView(stopBtn)
        qrView = ImageView(this).apply { setBackgroundColor(Color.WHITE); setPadding(dp(8), dp(8), dp(8), dp(8)); visibility = android.view.View.GONE }
        root.addView(qrView, LinearLayout.LayoutParams(dp(180), dp(180)).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(16) })
        codeView = tv("", 32f, "#58a6ff").apply { gravity = Gravity.CENTER; typeface = android.graphics.Typeface.MONOSPACE; letterSpacing = 0.15f }
        root.addView(codeView, LinearLayout.LayoutParams(-1, -2))
        setContentView(ScrollView(this).apply { setBackgroundColor(Color.parseColor("#0d1117")); addView(root) })

        startBtn.setOnClickListener {
            AlertDialog.Builder(this).setTitle("Screen share karein?")
                .setMessage("Aapki poori screen paired viewer ko bheji jayegi.")
                .setPositiveButton("Haan, share karo") { _, _ ->
                    val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                    captureLauncher.launch(mpm.createScreenCaptureIntent())
                }.setNegativeButton("Cancel", null).show()
        }
        stopBtn.setOnClickListener { startService(Intent(this, ShareService::class.java).setAction(ShareService.ACTION_STOP)) }
        ShareService.onStatus = { s -> runOnUiThread { render(s) } }
        render(if (ShareService.running) "WAITING VIEWER" else "STANDBY")
    }

    private fun beginSession(resultCode: Int, data: Intent) {
        val chars = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        val rnd = SecureRandom()
        val code = (1..6).map { chars[rnd.nextInt(chars.length)] }.joinToString("")
        val hash = MessageDigest.getInstance("SHA-256").digest(code.toByteArray()).joinToString("") { "%02x".format(it) }
        val sid = UUID.randomUUID().toString()
        codeView.text = code
        val m = QRCodeWriter().encode("""{"sid":"$sid","code":"$code"}""", BarcodeFormat.QR_CODE, 256, 256)
        val bmp = Bitmap.createBitmap(256, 256, Bitmap.Config.RGB_565)
        for (x in 0 until 256) for (y in 0 until 256) bmp.setPixel(x, y, if (m[x, y]) Color.BLACK else Color.WHITE)
        qrView.setImageBitmap(bmp); qrView.visibility = android.view.View.VISIBLE
        val i = Intent(this, ShareService::class.java).apply {
            action = ShareService.ACTION_START
            putExtra("rc", resultCode); putExtra("data", data)
            putExtra("sid", sid); putExtra("hash", hash); putExtra("alias", alias.text.toString().ifBlank { "Phone-A" })
        }
        ContextCompat.startForegroundService(this, i)
        render("WAITING VIEWER")
    }

    private fun render(s: String) {
        status.text = s
        val live = s != "STANDBY"
        startBtn.visibility = if (live) android.view.View.GONE else android.view.View.VISIBLE
        stopBtn.visibility = if (live) android.view.View.VISIBLE else android.view.View.GONE
        if (!live) { qrView.visibility = android.view.View.GONE; codeView.text = "" }
    }

    override fun onDestroy() { ShareService.onStatus = null; super.onDestroy() }
}
