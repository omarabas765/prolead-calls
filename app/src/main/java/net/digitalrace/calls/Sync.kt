package net.digitalrace.calls

import android.content.Context
import android.net.Uri
import android.provider.CallLog
import androidx.documentfile.provider.DocumentFile
import androidx.work.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit
import kotlin.math.abs

object Prefs {
    private fun p(c: Context) = c.getSharedPreferences("prolead", Context.MODE_PRIVATE)
    fun server(c: Context) = p(c).getString("server", "https://lead.digitalrace.net")!!
    fun token(c: Context) = p(c).getString("token", "")!!
    fun folder(c: Context) = p(c).getString("folder", "")!!
    fun status(c: Context) = p(c).getString("status", "لسه مفيش مزامنة")!!
    fun save(c: Context, server: String? = null, token: String? = null, folder: String? = null, status: String? = null) {
        p(c).edit().apply {
            server?.let { putString("server", it.trim().trimEnd('/')) }
            token?.let { putString("token", it.trim()) }
            folder?.let { putString("folder", it) }
            status?.let { putString("status", it) }
        }.apply()
    }
}

class HttpError(val code: Int) : IOException("http $code")

object Api {
    private fun open(c: Context, path: String, method: String): HttpURLConnection {
        val conn = URL(Prefs.server(c) + "/device" + path).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 20000
        conn.readTimeout = 120000
        conn.setRequestProperty("Authorization", "Bearer " + Prefs.token(c))
        return conn
    }

    private fun read(conn: HttpURLConnection): String {
        val code = conn.responseCode
        if (code !in 200..299) { conn.disconnect(); throw HttpError(code) }
        return conn.inputStream.bufferedReader().use { it.readText() }.also { conn.disconnect() }
    }

    fun ping(c: Context): String = JSONObject(read(open(c, "/ping", "GET"))).optString("device")

    fun sendCalls(c: Context, calls: JSONArray): JSONObject {
        val conn = open(c, "/calls", "POST")
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json")
        conn.outputStream.use { it.write(JSONObject().put("calls", calls).toString().toByteArray()) }
        return JSONObject(read(conn))
    }

    fun upload(c: Context, callId: String, uri: Uri, size: Long) {
        val conn = open(c, "/calls/$callId/recording", "POST")
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/octet-stream")
        conn.setFixedLengthStreamingMode(size)
        c.contentResolver.openInputStream(uri)!!.use { input -> conn.outputStream.use { input.copyTo(it) } }
        read(conn)
    }
}

data class CallEntry(val id: String, val number: String, val type: Int, val date: Long, val duration: Long)

// Finds the recorder's file for a call: Xiaomi names it like "Name(0100 123 4567)_20261210145501.mp3",
// so we match the number's last digits and/or the time the file was last written (call end).
object Recordings {
    private val AUDIO = Regex(".*\\.(mp3|m4a|amr|aac|ogg|wav|3gp|opus)$", RegexOption.IGNORE_CASE)

    fun find(c: Context, call: CallEntry): DocumentFile? {
        val folder = Prefs.folder(c).ifEmpty { return null }
        val root = DocumentFile.fromTreeUri(c, Uri.parse(folder)) ?: return null
        val tail = call.number.filter { it.isDigit() }.takeLast(9)
        val end = call.date + call.duration * 1000
        var best: DocumentFile? = null
        var bestScore = Long.MAX_VALUE
        for (f in root.listFiles()) {
            val name = f.name ?: continue
            if (!f.isFile || !AUDIO.matches(name)) continue
            val modified = f.lastModified()
            // Only files written around the end of this call
            if (modified < call.date - 60_000 || modified > end + 10 * 60_000) continue
            val numberMatch = tail.length >= 7 && name.filter { it.isDigit() }.contains(tail)
            val gap = abs(modified - end)
            if (!numberMatch && gap > 120_000) continue
            val score = gap - if (numberMatch) 3_600_000 else 0
            if (score < bestScore) { best = f; bestScore = score }
        }
        return best
    }
}

class SyncWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val c = applicationContext
        if (Prefs.token(c).isEmpty()) return Result.success()
        return try {
            val calls = readCallLog(c)
            val arr = JSONArray()
            calls.values.forEach {
                arr.put(JSONObject().put("id", it.id).put("number", it.number).put("type", typeName(it.type))
                    .put("date", it.date).put("duration", it.duration))
            }
            val res = Api.sendCalls(c, arr)
            val want = res.optJSONArray("want_recording") ?: JSONArray()
            var uploaded = 0
            var missing = 0
            for (i in 0 until want.length()) {
                val call = calls[want.getString(i)] ?: continue
                val file = Recordings.find(c, call)
                if (file == null) { missing++; continue }
                try { Api.upload(c, call.id, file.uri, file.length()); uploaded++ }
                catch (e: HttpError) { if (e.code == 401) throw e }
            }
            val now = java.text.SimpleDateFormat("d/M HH:mm", java.util.Locale.US).format(java.util.Date())
            var msg = "آخر مزامنة $now: ${res.optInt("stored")} مكالمة جديدة (${res.optInt("matched")} لليدز)، $uploaded تسجيل اترفع"
            if (missing > 0) msg += "، $missing تسجيل ملقيتوش"
            Prefs.save(c, status = msg)
            Result.success()
        } catch (e: HttpError) {
            Prefs.save(c, status = if (e.code == 401) "الكود غلط أو الموبايل اتفصل. اعمل كود جديد من صفحة المكالمات." else "السيرفر ردّ بخطأ ${e.code}")
            if (e.code == 401) Result.failure() else Result.retry()
        } catch (e: SecurityException) {
            Prefs.save(c, status = "محتاج صلاحية سجل المكالمات")
            Result.failure()
        } catch (e: IOException) {
            Prefs.save(c, status = "مفيش نت، هيجرّب تاني")
            Result.retry()
        }
    }

    private fun typeName(t: Int) = when (t) {
        CallLog.Calls.OUTGOING_TYPE -> "outgoing"
        CallLog.Calls.INCOMING_TYPE -> "incoming"
        CallLog.Calls.MISSED_TYPE -> "missed"
        CallLog.Calls.VOICEMAIL_TYPE -> "voicemail"
        CallLog.Calls.REJECTED_TYPE -> "rejected"
        CallLog.Calls.BLOCKED_TYPE -> "blocked"
        else -> "other"
    }

    private fun readCallLog(c: Context): Map<String, CallEntry> {
        val since = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(3)
        val out = LinkedHashMap<String, CallEntry>()
        c.contentResolver.query(
            CallLog.Calls.CONTENT_URI,
            arrayOf(CallLog.Calls._ID, CallLog.Calls.NUMBER, CallLog.Calls.TYPE, CallLog.Calls.DATE, CallLog.Calls.DURATION),
            "${CallLog.Calls.DATE} > ?", arrayOf(since.toString()), "${CallLog.Calls.DATE} DESC"
        )?.use { cur ->
            while (cur.moveToNext() && out.size < 500) {
                val e = CallEntry(cur.getLong(0).toString(), cur.getString(1) ?: "", cur.getInt(2), cur.getLong(3), cur.getLong(4))
                out[e.id] = e
            }
        }
        return out
    }

    companion object {
        private val net = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

        // Every 15 minutes, plus right after each call
        fun schedule(c: Context) {
            WorkManager.getInstance(c).enqueueUniquePeriodicWork("sync", ExistingPeriodicWorkPolicy.UPDATE,
                PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES).setConstraints(net).build())
        }

        fun now(c: Context, delaySeconds: Long = 0) {
            WorkManager.getInstance(c).enqueueUniqueWork("sync-now", ExistingWorkPolicy.REPLACE,
                OneTimeWorkRequestBuilder<SyncWorker>().setConstraints(net).setInitialDelay(delaySeconds, TimeUnit.SECONDS)
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES).build())
        }
    }
}
