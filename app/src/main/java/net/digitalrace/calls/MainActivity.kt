package net.digitalrace.calls

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.widget.*
import kotlin.concurrent.thread

// One screen: server + phone code, recordings folder, permissions, sync now, last status.
class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var folderText: TextView
    private val pickFolder = 7

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad); layoutDirection = View.LAYOUT_DIRECTION_RTL }
        fun label(t: String, bold: Boolean = false) = TextView(this).apply { text = t; textSize = if (bold) 18f else 14f; if (bold) setTypeface(null, Typeface.BOLD); setPadding(0, pad / 2, 0, pad / 4) }
        fun button(t: String, f: () -> Unit) = Button(this).apply { text = t; setOnClickListener { f() } }

        col.addView(label("مكالمات Pro Lead", true))
        col.addView(label("المكالمات مع الليدز بتتسجل لوحدها في النظام: ردّ ولا مردّش، والتسجيل."))

        col.addView(label("عنوان السيرفر"))
        val server = EditText(this).apply { setText(Prefs.server(this@MainActivity)); inputType = InputType.TYPE_TEXT_VARIATION_URI; textDirection = View.TEXT_DIRECTION_LTR }
        col.addView(server)
        col.addView(label("كود الموبايل (من صفحة المكالمات في النظام)"))
        val token = EditText(this).apply { hint = if (Prefs.token(this@MainActivity).isEmpty()) "pld_…" else "متحط ✓ (اكتب كود جديد لو عايز تغيّره)"; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD; textDirection = View.TEXT_DIRECTION_LTR }
        col.addView(token)
        col.addView(button("1) احفظ وجرّب الاتصال") {
            Prefs.save(this, server = server.text.toString(), token = token.text.toString().ifBlank { null })
            token.setText("")
            thread {
                val msg = try { "متوصل ✓ (${Api.ping(this)})" } catch (e: HttpError) { if (e.code == 401) "الكود غلط" else "خطأ ${e.code}" } catch (e: Exception) { "مش قادر أوصل للسيرفر" }
                runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_LONG).show(); if (msg.startsWith("متوصل")) SyncWorker.schedule(this) }
            }
        })
        col.addView(button("2) اسمح بقراءة سجل المكالمات") {
            requestPermissions(arrayOf(Manifest.permission.READ_CALL_LOG, Manifest.permission.READ_PHONE_STATE), 1)
        })
        col.addView(button("3) اختار فولدر تسجيلات المكالمات") {
            // Xiaomi: MIUI › sound_recorder › call_rec
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), pickFolder)
        })
        folderText = label("")
        col.addView(folderText)
        col.addView(button("4) اسمح للتطبيق يشتغل في الخلفية") { openBackgroundSettings() })
        col.addView(label("في شاومي: فعّل «التشغيل التلقائي»، وخلّي توفير البطارية «بلا قيود» للتطبيق ده، وإلا شاومي هيوقفه."))
        col.addView(button("زامن دلوقتي") { SyncWorker.now(this); Toast.makeText(this, "بيزامن…", Toast.LENGTH_SHORT).show() })
        status = label("")
        col.addView(status)

        setContentView(ScrollView(this).apply { addView(col) })
        if (Prefs.token(this).isNotEmpty()) SyncWorker.schedule(this)
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        val ok = checkSelfPermission(Manifest.permission.READ_CALL_LOG) == PackageManager.PERMISSION_GRANTED
        val folder = Prefs.folder(this)
        folderText.text = if (folder.isEmpty()) "لسه مختارتش فولدر: هيتسجل ردّ/مردّش بس من غير التسجيل" else "الفولدر: " + Uri.decode(folder).substringAfterLast(':')
        status.text = (if (ok) "" else "⚠ لسه مفيش صلاحية سجل المكالمات\n") + Prefs.status(this)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (requestCode == pickFolder && resultCode == RESULT_OK && uri != null) {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            Prefs.save(this, folder = uri.toString())
            refresh()
            SyncWorker.now(this)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refresh()
        SyncWorker.now(this)
    }

    private fun openBackgroundSettings() {
        // Xiaomi's autostart screen if it exists, else this app's settings page
        val miui = Intent().setComponent(ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"))
        try { startActivity(miui) } catch (e: Exception) {
            try { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) } catch (_: ActivityNotFoundException) {}
        }
    }
}
