package com.hypergym.data

import android.content.Context
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 小米运动健康（Mi Fitness）云端数据：登录凭据 + 加密请求 + 探测。
 *
 * 参考实现：
 *  - https://github.com/Aaron-gx/mihealth-api
 *  - https://github.com/ShawnDiego/HealthMi/tree/main/tools/mi-fitness-mcp-cn
 *
 * ⚠️ 小米没有官方开放 API，这里用的是其 App 的私有云端接口（hlth.io.mi.com，中国区）。
 * 只读取使用者自己的账号数据；凭据只存本机。
 *
 * 流程：
 *  1) 拿 userId + passToken（App 内 WebView 登录小米官方页后抓 Cookie）
 *  2) GET account.xiaomi.com/pass/serviceLogin?_json=true&sid=miothealth
 *     → 返回 ssecurity + location；再 GET location 收 Set-Cookie（serviceToken 等）
 *  3) 业务请求：nonce → signed_nonce=SHA256(ssecurity‖nonce) → RC4(drop 1024) 加密 data
 *     → 签名 rc4_hash__ / signature（SHA1）→ POST 到 hlth.io.mi.com
 *     → 响应 base64 → RC4 解密 → JSON {code, result}
 *
 * 本轮只做「探测」（抓原始返回看字段/单位），尚未做 wellness 聚合与同步。
 */
object MiFitness {

    private const val PREFS = "mi_fitness_auth"
    private const val KEY_USER = "user_id"
    private const val KEY_PASS = "pass_token"
    private const val KEY_SUMMARY = "last_summary"
    private const val PREF_PROBE = "mi_fitness_probe"
    private const val LOGIN_PREFIX = "&&&START&&&"
    private const val ACCOUNT_URL = "https://account.xiaomi.com/pass/serviceLogin?_json=true&sid=miothealth"
    private const val BASE_CN = "https://hlth.io.mi.com"
    private const val UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36"

    /** 探测用的 key 列表（覆盖两个参考仓库里已验证 / 可能存在的全部数据类型） */
    private val PROBE_KEYS = listOf(
        "steps", "calories", "sleep", "heart_rate", "resting_heart_rate",
        "spo2", "stress", "weight", "vo2_max", "intensity", "valid_stand",
        "energy", "pai", "blood_pressure", "blood_sugar", "abnormal_heart_beat",
    )

    data class Creds(val userId: String, val passToken: String)

    private class Session(
        var userId: String,
        var passToken: String,
        val ssecurity: ByteArray,
        val cookies: String,
    )

    // ---------------- 凭据（本机 SharedPreferences；正式版再做 Keystore 加密） ----------------

    fun loadCreds(context: Context): Creds {
        val sp = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return Creds(sp.getString(KEY_USER, "") ?: "", sp.getString(KEY_PASS, "") ?: "")
    }

    fun saveCreds(context: Context, c: Creds) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_USER, c.userId)
            .putString(KEY_PASS, c.passToken)
            .apply()
    }

    fun clearCreds(context: Context) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove(KEY_USER).remove(KEY_PASS).apply()
    }

    fun hasCreds(context: Context): Boolean {
        val c = loadCreds(context)
        return c.userId.isNotBlank() && c.passToken.isNotBlank()
    }

    fun lastProbeSummary(context: Context): String =
        context.applicationContext.getSharedPreferences(PREF_PROBE, Context.MODE_PRIVATE)
            .getString(KEY_SUMMARY, "") ?: ""

    // ---------------- 加密 ----------------

    private fun b64(b: ByteArray): String = Base64.encodeToString(b, Base64.NO_WRAP)

    private fun sha1(b: ByteArray): ByteArray = MessageDigest.getInstance("SHA-1").digest(b)

    private fun sha256(a: ByteArray, b: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(a)
        md.update(b)
        return md.digest()
    }

    /** RC4，丢弃前 1024 字节（与小米客户端一致） */
    private fun rc4(key: ByteArray, payload: ByteArray): ByteArray {
        val s = IntArray(256) { it }
        var j = 0
        for (i in 0 until 256) {
            j = (j + s[i] + (key[i % key.size].toInt() and 0xFF)) and 0xFF
            val t = s[i]; s[i] = s[j]; s[j] = t
        }
        var i = 0
        j = 0
        fun nextByte(): Int {
            i = (i + 1) and 0xFF
            j = (j + s[i]) and 0xFF
            val t = s[i]; s[i] = s[j]; s[j] = t
            return s[(s[i] + s[j]) and 0xFF]
        }
        repeat(1024) { nextByte() }
        val out = ByteArray(payload.size)
        for (k in payload.indices) out[k] = (payload[k].toInt() xor nextByte()).toByte()
        return out
    }

    /** nonce = 8 字节随机 + 4 字节「当前分钟数」大端 */
    private fun genNonce(): ByteArray {
        val out = ByteArray(12)
        val rnd = ByteArray(8)
        SecureRandom().nextBytes(rnd)
        System.arraycopy(rnd, 0, out, 0, 8)
        val minutes = (System.currentTimeMillis() / 60000L).toInt()
        out[8] = (minutes ushr 24).toByte()
        out[9] = (minutes ushr 16).toByte()
        out[10] = (minutes ushr 8).toByte()
        out[11] = minutes.toByte()
        return out
    }

    private fun signature(method: String, path: String, data: String, rc4Hash: String?, signedNonce: ByteArray): String {
        val sb = StringBuilder()
        sb.append(method).append('&').append(path).append("&data=").append(data)
        if (rc4Hash != null) sb.append("&rc4_hash__=").append(rc4Hash)
        sb.append('&').append(b64(signedNonce))
        return b64(sha1(sb.toString().toByteArray(Charsets.UTF_8)))
    }

    // ---------------- HTTP ----------------

    private data class HttpResult(val code: Int, val body: String, val setCookies: List<String>)

    private fun httpHttp(method: String, urlStr: String, headers: Map<String, String>, form: String? = null): HttpResult {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 20000
                readTimeout = 30000
                instanceFollowRedirects = false
                for ((k, v) in headers) setRequestProperty(k, v)
                if (form != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                }
            }
            if (form != null) conn.outputStream.use { it.write(form.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            val setCookies = conn.headerFields.filterKeys { it != null && it.equals("Set-Cookie", true) }.values.flatten()
            HttpResult(code, body, setCookies)
        } catch (t: Throwable) {
            HttpResult(-1, t.message ?: t.javaClass.simpleName, emptyList())
        } finally {
            conn?.disconnect()
        }
    }

    private fun absorbCookies(setCookies: List<String>, jar: MutableMap<String, String>) {
        for (line in setCookies) {
            val nv = line.substringBefore(';').trim()
            val i = nv.indexOf('=')
            if (i > 0) jar[nv.substring(0, i).trim()] = nv.substring(i + 1).trim()
        }
    }

    private fun cookieHeader(jar: Map<String, String>): String =
        jar.entries.joinToString("; ") { "${it.key}=${it.value}" }

    // ---------------- 登录 / 会话 ----------------

    /** 用 userId + passToken 换 ssecurity 与 serviceToken 会话 Cookie（会更新本地缓存的 passToken） */
    private fun login(creds: Creds): Session {
        val r1 = httpHttp(
            "GET", ACCOUNT_URL,
            mapOf(
                "Cookie" to "userId=${creds.userId}; passToken=${creds.passToken}",
                "User-Agent" to UA,
            ),
        )
        if (r1.code !in 200..299) throw RuntimeException("小米登录换取会话失败 HTTP ${r1.code}")
        var text = r1.body.trimStart('\uFEFF')
        if (text.startsWith(LOGIN_PREFIX)) text = text.substring(LOGIN_PREFIX.length)
        val j = try {
            JSONObject(text)
        } catch (t: Throwable) {
            throw RuntimeException("小米登录响应解析失败（可能被风控/凭据过期）")
        }
        val ssecurityStr = j.optString("ssecurity", "")
        val location = j.optString("location", "")
        if (ssecurityStr.isEmpty() || location.isEmpty()) {
            throw RuntimeException("小米登录响应缺少 ssecurity/location（code=${j.opt("code")}）")
        }
        val session = Session(
            userId = j.optString("userId", creds.userId),
            passToken = j.optString("passToken", creds.passToken),
            ssecurity = Base64.decode(ssecurityStr, Base64.DEFAULT),
            cookies = "",
        )
        val jar = LinkedHashMap<String, String>()
        absorbCookies(r1.setCookies, jar)
        val r2 = httpHttp("GET", location, mapOf("Cookie" to cookieHeader(jar), "User-Agent" to UA))
        absorbCookies(r2.setCookies, jar)
        if (jar.isEmpty()) throw RuntimeException("小米会话 Cookie 为空（HTTP ${r2.code}）")
        return Session(session.userId, session.passToken, session.ssecurity, cookieHeader(jar))
    }

    /** 调一个 hlth.io.mi.com 接口，返回 result 对象 */
    private fun apiPost(s: Session, path: String, payload: JSONObject): JSONObject {
        val nonce = genNonce()
        val signedNonce = sha256(s.ssecurity, nonce)
        val data = payload.toString()
        val rc4Hash = signature("POST", path, data, null, signedNonce)
        val encData = b64(rc4(signedNonce, data.toByteArray(Charsets.UTF_8)))
        val encHash = b64(rc4(signedNonce, rc4Hash.toByteArray(Charsets.UTF_8)))
        val sig = signature("POST", path, encData, encHash, signedNonce)
        val form = "data=" + URLEncoder.encode(encData, "UTF-8") +
            "&rc4_hash__=" + URLEncoder.encode(encHash, "UTF-8") +
            "&signature=" + URLEncoder.encode(sig, "UTF-8") +
            "&_nonce=" + URLEncoder.encode(b64(nonce), "UTF-8")
        val r = httpHttp("POST", BASE_CN + path, mapOf("Cookie" to s.cookies, "User-Agent" to UA), form)
        if (r.code !in 200..299) throw RuntimeException("HTTP ${r.code} " + r.body.take(100))
        val plain = try {
            rc4(signedNonce, Base64.decode(r.body.trim(), Base64.DEFAULT)).toString(Charsets.UTF_8)
        } catch (t: Throwable) {
            throw RuntimeException("响应解密失败: " + r.body.take(80))
        }
        val obj = try {
            JSONObject(plain)
        } catch (t: Throwable) {
            throw RuntimeException("响应不是 JSON: " + plain.take(80))
        }
        val code = obj.optInt("code", -1)
        if (code != 0) throw RuntimeException("小米云 code=$code " + obj.optString("message", ""))
        return obj.optJSONObject("result") ?: JSONObject()
    }

    private fun fetchKey(s: Session, key: String, startSec: Long, endSec: Long): JSONArray {
        val out = JSONArray()
        var nextKey: String? = null
        val seen = HashSet<String>()
        var page = 0
        while (true) {
            if (++page > 80) throw RuntimeException("翻页超过上限")
            val p = JSONObject()
                .put("start_time", startSec)
                .put("end_time", endSec)
                .put("key", key)
            if (nextKey != null) p.put("next_key", nextKey)
            val res = apiPost(s, "/app/v1/data/get_fitness_data_by_time", p)
            val list = res.optJSONArray("data_list")
            if (list != null) for (i in 0 until list.length()) out.put(list.get(i))
            val hasMore = res.optBoolean("has_more", false)
            val nk = res.optString("next_key", "")
            if (!hasMore || nk.isEmpty()) break
            if (!seen.add(nk)) throw RuntimeException("翻页游标循环")
            nextKey = nk
            Thread.sleep(250)
        }
        return out
    }

    // ---------------- 按时间窗拉取（给 wellness 同步用） ----------------

    /**
     * 登录后按 7 天一段拉取多个 key 的原始数据（key → JSONArray）。
     * 单个 key 失败只记录到 onLog，不影响其它 key。调用方必须在后台线程。
     */
    fun fetchRange(
        context: Context,
        keys: List<String>,
        startSec: Long,
        endSec: Long,
        onLog: ((String) -> Unit)? = null,
    ): JSONObject {
        val creds = loadCreds(context)
        if (creds.userId.isBlank() || creds.passToken.isBlank()) throw IllegalStateException("未登录小米账号")
        val session = login(creds)
        if (session.userId != creds.userId || session.passToken != creds.passToken) {
            saveCreds(context, Creds(session.userId, session.passToken))
        }
        val out = JSONObject()
        for (k in keys) out.put(k, JSONArray())
        var chunkStart = startSec
        while (chunkStart <= endSec) {
            val chunkEnd = minOf(endSec, chunkStart + 7L * 86400L - 1)
            for (key in keys) {
                try {
                    val items = fetchKey(session, key, chunkStart, chunkEnd)
                    val arr = out.getJSONArray(key)
                    for (i in 0 until items.length()) arr.put(items.get(i))
                } catch (t: Throwable) {
                    onLog?.invoke("$key 获取失败: " + (t.message ?: t.javaClass.simpleName))
                }
                Thread.sleep(200)
            }
            chunkStart = chunkEnd + 1
        }
        return out
    }

    // ---------------- 探测 ----------------

    private fun itemValue(o: JSONObject): JSONObject {
        val v = o.opt("value")
        return when (v) {
            is JSONObject -> v
            is String -> try { JSONObject(v) } catch (t: Throwable) { JSONObject() }
            else -> JSONObject()
        }
    }

    private fun fmtTs(sec: Long, tz: TimeZone): String {
        val f = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
        f.timeZone = tz
        return f.format(Date(sec * 1000L))
    }

    private fun summarize(key: String, items: JSONArray, tz: TimeZone): String {
        val n = items.length()
        if (n == 0) return "$key: 0 条（无数据）"
        val vkeys = LinkedHashSet<String>()
        for (i in 0 until minOf(n, 30)) {
            val v = itemValue(items.getJSONObject(i))
            for (k in v.keys()) vkeys.add(k)
        }
        val head = "$key: $n 条 | value字段: " + vkeys.joinToString(",")
        when (key) {
            "steps" -> {
                var sum = 0L
                val minutes = HashSet<Long>()
                val sids = HashSet<String>()
                var first = Long.MAX_VALUE
                var last = Long.MIN_VALUE
                for (i in 0 until n) {
                    val o = items.getJSONObject(i)
                    val t = o.optLong("time", 0)
                    first = minOf(first, t); last = maxOf(last, t)
                    sum += itemValue(o).optLong("steps", 0)
                    minutes.add(t)
                    sids.add(o.optString("sid"))
                }
                return "$head\n  步数合计 $sum | 唯一分钟 ${minutes.size} | 来源数 ${sids.size} | ${fmtTs(first, tz)} ~ ${fmtTs(last, tz)}"
            }
            "calories" -> {
                var sum = 0.0
                for (i in 0 until n) sum += itemValue(items.getJSONObject(i)).optDouble("calories", 0.0)
                return "$head\n  热量合计 ${"%.0f".format(sum)}"
            }
            "heart_rate" -> {
                var sum = 0.0; var min = Int.MAX_VALUE; var max = Int.MIN_VALUE; var cnt = 0
                for (i in 0 until n) {
                    val b = itemValue(items.getJSONObject(i)).optInt("bpm", 0)
                    if (b > 0) { sum += b; min = minOf(min, b); max = maxOf(max, b); cnt++ }
                }
                return "$head\n  平均 ${"%.0f".format(if (cnt > 0) sum / cnt else 0.0)} | 最低 $min | 最高 $max | 采样 $cnt"
            }
            "resting_heart_rate" -> {
                val sb = StringBuilder(head)
                val start = maxOf(0, n - 3)
                for (i in start until n) {
                    val o = items.getJSONObject(i)
                    val v = itemValue(o)
                    sb.append("\n  t=").append(fmtTs(o.optLong("time", 0), tz))
                        .append(" bpm=").append(v.optInt("bpm", 0))
                }
                return sb.toString()
            }
            "sleep" -> {
                val sb = StringBuilder(head)
                for (i in 0 until minOf(n, 5)) {
                    val o = items.getJSONObject(i)
                    val v = itemValue(o)
                    val bed = v.optLong("bedtime", v.optLong("device_bedtime", v.optLong("bed_timestamp", 0)))
                    val wake = v.optLong("wake_up_time", v.optLong("device_wake_up_time", v.optLong("out_bed_timestamp", 0)))
                    val dur = v.opt("duration")
                    val awake = v.opt("awake_duration")
                    val score = v.opt("score")
                    val hrv = v.opt("avg_hrv")
                    val hrvMed = v.opt("hrv_median")
                    val breath = v.opt("avg_breath")
                    val nap = v.opt("is_nap")
                    sb.append("\n  记录").append(i + 1)
                        .append(" bed=").append(fmtTs(bed, tz))
                        .append(" wake=").append(fmtTs(wake, tz))
                        .append(" duration=").append(dur)
                        .append(" awake=").append(awake)
                        .append(" score=").append(score)
                        .append(" avg_hrv=").append(hrv)
                        .append(" hrv_median=").append(hrvMed)
                        .append(" avg_breath=").append(breath)
                        .append(" nap=").append(nap)
                    val segs = v.optJSONArray("items")
                    if (segs != null && segs.length() > 0) {
                        val byState = LinkedHashMap<String, Int>()
                        for (s in 0 until segs.length()) {
                            val seg = segs.optJSONObject(s) ?: continue
                            val st = seg.optString("state", "?")
                            val mins = ((seg.optLong("end_time", 0) - seg.optLong("start_time", 0)) / 60).toInt()
                            byState[st] = (byState[st] ?: 0) + mins
                        }
                        sb.append("\n    分期(分钟): ").append(byState.entries.joinToString(" ") { "state${it.key}=${it.value}" })
                    }
                }
                return sb.toString()
            }
            "spo2" -> {
                var sum = 0.0; var cnt = 0; var min = Double.MAX_VALUE; var max = Double.MIN_VALUE
                for (i in 0 until n) {
                    val v = itemValue(items.getJSONObject(i))
                    val x = v.optDouble("spo2", v.optDouble("value", Double.NaN))
                    if (!x.isNaN() && x > 0) { sum += x; cnt++; min = minOf(min, x); max = maxOf(max, x) }
                }
                return "$head\n  平均 ${"%.1f".format(if (cnt > 0) sum / cnt else 0.0)} | 最低 $min | 最高 $max"
            }
            "stress" -> {
                var sum = 0.0; var cnt = 0; var min = 0; var max = 0
                for (i in 0 until n) {
                    val v = itemValue(items.getJSONObject(i))
                    val x = v.optInt("stress", v.optInt("score", v.optInt("value", -1)))
                    if (x >= 0) { sum += x; cnt++; min = if (cnt == 1) x else minOf(min, x); max = if (cnt == 1) x else maxOf(max, x) }
                }
                return "$head\n  平均 ${"%.1f".format(if (cnt > 0) sum / cnt else 0.0)} | 最低 $min | 最高 $max"
            }
            "weight" -> {
                val o = items.getJSONObject(n - 1)
                return "$head\n  最近一条 t=${fmtTs(o.optLong("time", 0), tz)} " + itemValue(o).toString().take(220)
            }
            else -> {
                val o = items.getJSONObject(0)
                return "$head\n  样例 t=${fmtTs(o.optLong("time", 0), tz)} " + itemValue(o).toString().take(260)
            }
        }
    }

    /**
     * 拉最近 [days] 天（含今天，Asia/Shanghai）的云端原始数据并生成探测摘要。
     * 会同步登录（换取会话）→ 逐 key 拉取 → 统计 → 写文件。
     * 调用方必须放在后台线程。
     */
    fun probe(context: Context, days: Int = 3): String {
        val creds = loadCreds(context)
        if (creds.userId.isBlank() || creds.passToken.isBlank()) {
            throw IllegalStateException("未登录小米账号")
        }
        val session = login(creds)
        if (session.userId != creds.userId || session.passToken != creds.passToken) {
            saveCreds(context, Creds(session.userId, session.passToken))
        }
        val tz = TimeZone.getTimeZone("Asia/Shanghai")
        val cal = Calendar.getInstance(tz)
        cal.set(Calendar.HOUR_OF_DAY, 0); cal.set(Calendar.MINUTE, 0); cal.set(Calendar.SECOND, 0); cal.set(Calendar.MILLISECOND, 0)
        val endSec = cal.timeInMillis / 1000L + 86400L - 1
        cal.add(Calendar.DAY_OF_YEAR, -(days - 1))
        val startSec = cal.timeInMillis / 1000L

        val raw = JSONObject()
        raw.put("probe_at", System.currentTimeMillis() / 1000L)
        raw.put("start_time", startSec)
        raw.put("end_time", endSec)
        val rawKeys = JSONObject()
        val sb = StringBuilder()
        val df = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).also { it.timeZone = tz }
        sb.append("范围 ").append(df.format(Date(startSec * 1000L))).append(" ~ ").append(df.format(Date(endSec * 1000L))).append("（Asia/Shanghai）")
        for (key in PROBE_KEYS) {
            try {
                val items = fetchKey(session, key, startSec, endSec)
                rawKeys.put(key, items)
                sb.append("\n").append(summarize(key, items, tz))
            } catch (t: Throwable) {
                sb.append("\n").append(key).append(": 失败 — ").append(t.message)
            }
            Thread.sleep(200)
        }
        raw.put("keys", rawKeys)
        val file = try {
            val dir = context.getExternalFilesDir(null)
            if (dir != null) {
                dir.mkdirs()
                val f = File(dir, "xiaomi_probe.json")
                f.writeText(raw.toString())
                f.absolutePath
            } else null
        } catch (t: Throwable) {
            null
        }
        if (file != null) sb.append("\n原始 JSON: ").append(file)
        val summary = sb.toString()
        context.applicationContext.getSharedPreferences(PREF_PROBE, Context.MODE_PRIVATE)
            .edit().putString(KEY_SUMMARY, summary).apply()
        return summary
    }
}
