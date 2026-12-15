package com.hypergym.data

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/**
 * 小米运动健康（Mi Fitness）云端数据 → intervals.icu Wellness。
 *
 * 规则（已与用户确认）：
 *  - 每晚 22:00 自动同步（WorkManager 定时）+ 打开 App 补跑 + 手动同步
 *  - **睡眠记到「入睡那晚」的日期**（12-14 夜里睡、12-15 早醒 → 记 12-14）
 *  - 一天多段睡眠只取主睡眠（睡着时间最长的一段，跳过午睡）
 *  - sleepQuality 按 intervals 官方口径换算：score ≥90→1、≥80→2、≥60→3、否则 4（1 最好）
 *  - HRV 写 hrvSDNN（小米是 SDNN 口径）；压力 0–100 换算为 1–4（<30/60/80）
 *
 * 写入：PUT /api/v1/athlete/{id}/wellness-bulk（数组，每项 id=日期；只更新传入字段）
 *
 * 字段来源（小米 key → intervals Wellness）：
 *  steps→steps、calories→kcalConsumed、sleep→sleepSecs/sleepScore/sleepQuality/
 *  hrvSDNN/respiration/avgSleepingHR、resting_heart_rate→restingHR、spo2→spO2、
 *  stress→stress(1–4)、weight→weight/bodyFat、vo2_max→vo2max、
 *  blood_pressure→systolic/diastolic、blood_sugar→bloodGlucose
 */
object MiWellnessSync {

    private const val PREF = "mi_fitness_sync"
    private const val K_AUTO = "auto"
    private const val K_LAST_AT = "last_sync_at"
    private const val K_LAST_RESULT = "last_result"
    private const val K_LAST_DAY = "last_sync_day"
    private val TZ: TimeZone = TimeZone.getTimeZone("Asia/Shanghai")
    private val KEYS = listOf(
        "steps", "calories", "sleep", "heart_rate", "resting_heart_rate",
        "spo2", "stress", "weight", "vo2_max", "blood_pressure", "blood_sugar",
    )

    data class SyncOutcome(val ok: Boolean, val message: String, val days: Int)

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    fun isAuto(c: Context): Boolean = prefs(c).getBoolean(K_AUTO, true)
    fun setAuto(c: Context, on: Boolean) {
        prefs(c).edit().putBoolean(K_AUTO, on).apply()
    }

    fun lastResultText(c: Context): String {
        val p = prefs(c)
        val r = p.getString(K_LAST_RESULT, "") ?: ""
        val at = p.getLong(K_LAST_AT, 0L)
        if (r.isBlank() || at <= 0L) return "尚未同步过"
        val f = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).also { it.timeZone = TZ }
        return "上次同步 ${f.format(Date(at))}：$r"
    }

    fun lastSyncDay(c: Context): String = prefs(c).getString(K_LAST_DAY, "") ?: ""
    fun lastSyncAt(c: Context): Long = prefs(c).getLong(K_LAST_AT, 0L)

    /** 当前日期（Asia/Shanghai，yyyy-MM-dd） */
    fun today(): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).also { it.timeZone = TZ }.format(Date())

    private fun dayOf(sec: Long): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).also { it.timeZone = TZ }.format(Date(sec * 1000L))

    private fun round1(x: Double): Double = Math.round(x * 10.0) / 10.0

    private fun itemValueOf(o: JSONObject): JSONObject {
        val v = o.opt("value")
        return when (v) {
            is JSONObject -> v
            is String -> try { JSONObject(v) } catch (t: Throwable) { JSONObject() }
            else -> JSONObject()
        }
    }

    private fun asDouble(o: JSONObject, k: String): Double? {
        if (!o.has(k) || o.isNull(k)) return null
        return when (val v = o.opt(k)) {
            is Number -> v.toDouble()
            is String -> v.trim().toDoubleOrNull()
            else -> null
        }
    }

    private fun firstNumber(v: JSONObject, vararg keys: String): Double? {
        for (k in keys) {
            val x = asDouble(v, k)
            if (x != null) return x
        }
        return null
    }

    private class SleepAgg(
        val asleepSec: Int,
        val score: Double?,
        val hrv: Double?,
        val breath: Double?,
        val avgHr: Double?,
    )

    /**
     * 把原始云端数据（key → JSONArray）聚合成 intervals Wellness 数组（每天一项，带 id=yyyy-MM-dd）。
     * 纯函数，不碰网络。
     */
    fun buildWellness(raw: JSONObject): JSONArray {
        val days = LinkedHashMap<String, JSONObject>()
        fun dayOfPut(d: String): JSONObject = days.getOrPut(d) { JSONObject().put("id", d) }

        // 1) steps：同一分钟去重取最大值（避免手表/手机多来源重复），再按天求和
        raw.optJSONArray("steps")?.let { arr ->
            val perMin = HashMap<Long, Double>()
            for (i in 0 until arr.length()) {
                val it = arr.optJSONObject(i) ?: continue
                val t = it.optLong("time", 0)
                if (t <= 0) continue
                val s = asDouble(itemValueOf(it), "steps") ?: continue
                val old = perMin[t]
                if (old == null || s > old) perMin[t] = s
            }
            val perDay = HashMap<String, Double>()
            for ((t, s) in perMin) {
                val d = dayOf(t)
                perDay[d] = (perDay[d] ?: 0.0) + s
            }
            for ((d, s) in perDay) dayOfPut(d).put("steps", Math.round(s).toInt())
        }

        // 2) calories：同样按分钟去重后按天求和 → kcalConsumed（总热量）
        raw.optJSONArray("calories")?.let { arr ->
            val perMin = HashMap<Long, Double>()
            for (i in 0 until arr.length()) {
                val it = arr.optJSONObject(i) ?: continue
                val t = it.optLong("time", 0)
                if (t <= 0) continue
                val c = asDouble(itemValueOf(it), "calories") ?: continue
                val old = perMin[t]
                if (old == null || c > old) perMin[t] = c
            }
            val perDay = HashMap<String, Double>()
            for ((t, c) in perMin) {
                val d = dayOf(t)
                perDay[d] = (perDay[d] ?: 0.0) + c
            }
            for ((d, c) in perDay) dayOfPut(d).put("kcalConsumed", Math.round(c).toInt())
        }

        // 3) 心率采样（给「睡眠平均心率」用）
        val hrPoints = ArrayList<Pair<Long, Double>>()
        raw.optJSONArray("heart_rate")?.let { arr ->
            for (i in 0 until arr.length()) {
                val it = arr.optJSONObject(i) ?: continue
                val t = it.optLong("time", 0)
                val bpm = asDouble(itemValueOf(it), "bpm") ?: continue
                if (bpm > 0 && t > 0) hrPoints.add(t to bpm)
            }
        }

        // 4) sleep：记到入睡那天；同一天取睡着时间最长的一段；跳过午睡
        raw.optJSONArray("sleep")?.let { arr ->
            val best = HashMap<String, SleepAgg>()
            for (i in 0 until arr.length()) {
                val it = arr.optJSONObject(i) ?: continue
                val v = itemValueOf(it)
                if (v.optBoolean("is_nap", false)) continue
                val bed = firstNumber(v, "bedtime", "device_bedtime", "bed_timestamp")?.toLong() ?: continue
                val wake = firstNumber(v, "wake_up_time", "device_wake_up_time", "out_bed_timestamp")?.toLong()
                    ?: it.optLong("time", 0).takeIf { x -> x > 0 } ?: continue
                if (wake <= bed || bed <= 0) continue
                val span = (wake - bed).toDouble()

                var asleep = 0.0
                val stages = v.optJSONArray("items")
                if (stages != null && stages.length() > 0) {
                    for (si in 0 until stages.length()) {
                        val seg = stages.optJSONObject(si) ?: continue
                        val st = seg.optInt("state", -1)
                        val a = seg.optLong("start_time", 0)
                        val b = seg.optLong("end_time", 0)
                        if (b > a && st in 2..4) asleep += (b - a).toDouble() // 2 深 / 3 浅 / 4 REM
                    }
                }
                if (asleep <= 0.0) {
                    val dur = firstNumber(v, "duration")
                    val awake = firstNumber(v, "awake_duration", "sleep_awake_duration") ?: 0.0
                    val durSec = if (dur != null) (if (dur <= 1440.0) dur * 60 else dur) else span
                    val awakeSec = if (awake <= 1440.0) awake * 60 else awake
                    asleep = maxOf(0.0, durSec - awakeSec)
                    if (asleep <= 0.0) asleep = span
                }
                val asleepSec = Math.min(asleep, span).toInt()
                if (asleepSec <= 0) continue

                var hrSum = 0.0
                var hrCnt = 0
                for ((t, bpm) in hrPoints) {
                    if (t in bed..wake) { hrSum += bpm; hrCnt++ }
                }
                val agg = SleepAgg(
                    asleepSec = asleepSec,
                    score = firstNumber(v, "score", "sleep_score"),
                    hrv = firstNumber(v, "avg_hrv", "hrv_median"),
                    breath = firstNumber(v, "avg_breath"),
                    avgHr = if (hrCnt > 0) hrSum / hrCnt else null,
                )
                val d = dayOf(bed) // ★ 入睡那天
                val cur = best[d]
                if (cur == null || agg.asleepSec > cur.asleepSec) best[d] = agg
            }
            for ((d, a) in best) {
                val o = dayOfPut(d)
                o.put("sleepSecs", a.asleepSec)
                if (a.score != null && a.score > 0) {
                    o.put("sleepScore", a.score)
                    o.put("sleepQuality", when {
                        a.score >= 90 -> 1
                        a.score >= 80 -> 2
                        a.score >= 60 -> 3
                        else -> 4
                    })
                }
                if (a.hrv != null && a.hrv > 0) o.put("hrvSDNN", round1(a.hrv))
                if (a.breath != null && a.breath > 0) o.put("respiration", round1(a.breath))
                if (a.avgHr != null) o.put("avgSleepingHR", round1(a.avgHr))
            }
        }

        // 5) resting_heart_rate：每天最后一条 → restingHR
        raw.optJSONArray("resting_heart_rate")?.let { arr ->
            val last = HashMap<String, Pair<Long, Double>>()
            for (i in 0 until arr.length()) {
                val it = arr.optJSONObject(i) ?: continue
                val v = itemValueOf(it)
                val ts = firstNumber(v, "date_time")?.toLong() ?: it.optLong("time", 0)
                val bpm = firstNumber(v, "bpm") ?: continue
                if (bpm <= 0 || ts <= 0) continue
                val d = dayOf(ts)
                val cur = last[d]
                if (cur == null || ts >= cur.first) last[d] = ts to bpm
            }
            for ((d, p) in last) dayOfPut(d).put("restingHR", Math.round(p.second).toInt())
        }

        // 6) spo2：当天均值 → spO2
        raw.optJSONArray("spo2")?.let { arr ->
            val sum = HashMap<String, Double>()
            val cnt = HashMap<String, Int>()
            for (i in 0 until arr.length()) {
                val it = arr.optJSONObject(i) ?: continue
                val v = itemValueOf(it)
                val ts = firstNumber(v, "time")?.toLong() ?: it.optLong("time", 0)
                val x = firstNumber(v, "spo2", "value") ?: continue
                if (x <= 0 || ts <= 0) continue
                val d = dayOf(ts)
                sum[d] = (sum[d] ?: 0.0) + x
                cnt[d] = (cnt[d] ?: 0) + 1
            }
            for (d in sum.keys) dayOfPut(d).put("spO2", round1(sum[d]!! / cnt[d]!!))
        }

        // 7) stress：当天均值(0–100) → intervals 1–4（<30→1、<60→2、<80→3、否则 4）
        raw.optJSONArray("stress")?.let { arr ->
            val sum = HashMap<String, Double>()
            val cnt = HashMap<String, Int>()
            for (i in 0 until arr.length()) {
                val it = arr.optJSONObject(i) ?: continue
                val v = itemValueOf(it)
                val ts = firstNumber(v, "time")?.toLong() ?: it.optLong("time", 0)
                val x = firstNumber(v, "stress", "score", "value") ?: continue
                if (x < 0 || ts <= 0) continue
                val d = dayOf(ts)
                sum[d] = (sum[d] ?: 0.0) + x
                cnt[d] = (cnt[d] ?: 0) + 1
            }
            for (d in sum.keys) {
                val avg = sum[d]!! / cnt[d]!!
                dayOfPut(d).put("stress", when {
                    avg < 30 -> 1
                    avg < 60 -> 2
                    avg < 80 -> 3
                    else -> 4
                })
            }
        }

        // 8) weight：当天最后一条 → weight / bodyFat（体检秤）
        raw.optJSONArray("weight")?.let { arr ->
            val last = HashMap<String, Pair<Long, JSONObject>>()
            for (i in 0 until arr.length()) {
                val it = arr.optJSONObject(i) ?: continue
                val t = it.optLong("time", 0)
                if (t <= 0) continue
                val d = dayOf(t)
                val cur = last[d]
                if (cur == null || t >= cur.first) last[d] = t to itemValueOf(it)
            }
            for ((d, p) in last) {
                val v = p.second
                val o = dayOfPut(d)
                firstNumber(v, "weight")?.let { if (it > 0) o.put("weight", round1(it)) }
                firstNumber(v, "body_fat_rate", "body_fat", "fat_rate")?.let {
                    if (it > 0) o.put("bodyFat", round1(if (it <= 1.0) it * 100 else it))
                }
            }
        }

        // 9) vo2_max / blood_pressure / blood_sugar：每天最后一条
        raw.optJSONArray("vo2_max")?.let { arr ->
            val last = HashMap<String, Pair<Long, Double>>()
            for (i in 0 until arr.length()) {
                val it = arr.optJSONObject(i) ?: continue
                val v = itemValueOf(it)
                val t = it.optLong("time", 0)
                val x = firstNumber(v, "vo2_max", "vo2max", "vo2", "value") ?: continue
                if (t <= 0 || x <= 0) continue
                val cur = last[dayOf(t)]
                if (cur == null || t >= cur.first) last[dayOf(t)] = t to x
            }
            for ((d, p) in last) dayOfPut(d).put("vo2max", round1(p.second))
        }
        raw.optJSONArray("blood_pressure")?.let { arr ->
            val last = HashMap<String, Pair<Long, Pair<Double, Double>>>()
            for (i in 0 until arr.length()) {
                val it = arr.optJSONObject(i) ?: continue
                val v = itemValueOf(it)
                val t = it.optLong("time", 0)
                val sys = firstNumber(v, "systolic", "sbp", "high", "systolic_pressure") ?: continue
                val dia = firstNumber(v, "diastolic", "dbp", "low", "diastolic_pressure") ?: continue
                if (t <= 0 || sys <= 0 || dia <= 0) continue
                val cur = last[dayOf(t)]
                if (cur == null || t >= cur.first) last[dayOf(t)] = t to (sys to dia)
            }
            for ((d, p) in last) {
                val o = dayOfPut(d)
                o.put("systolic", Math.round(p.second.first).toInt())
                o.put("diastolic", Math.round(p.second.second).toInt())
            }
        }
        raw.optJSONArray("blood_sugar")?.let { arr ->
            val last = HashMap<String, Pair<Long, Double>>()
            for (i in 0 until arr.length()) {
                val it = arr.optJSONObject(i) ?: continue
                val v = itemValueOf(it)
                val t = it.optLong("time", 0)
                val x = firstNumber(v, "blood_sugar", "glucose", "blood_glucose", "value") ?: continue
                if (t <= 0 || x <= 0) continue
                val cur = last[dayOf(t)]
                if (cur == null || t >= cur.first) last[dayOf(t)] = t to x
            }
            for ((d, p) in last) dayOfPut(d).put("bloodGlucose", round1(p.second))
        }

        // 只输出真的有字段的天，按日期升序
        val out = JSONArray()
        for ((_, o) in days.entries.sortedBy { it.key }) {
            if (o.length() > 1) out.put(o)
        }
        return out
    }

    /**
     * 同步最近 [days] 天（含今天，Asia/Shanghai）：
     * 拉小米云 → 聚合 → 写 intervals Wellness。调用方必须在后台线程。
     */
    fun sync(context: Context, days: Int, onLog: ((String) -> Unit)? = null): SyncOutcome {
        val log = { s: String -> onLog?.invoke(s) }
        if (!MiFitness.hasCreds(context)) {
            val o = SyncOutcome(false, "未登录小米账号", 0)
            record(context, o)
            return o
        }
        val cal = Calendar.getInstance(TZ)
        cal.set(Calendar.HOUR_OF_DAY, 0); cal.set(Calendar.MINUTE, 0); cal.set(Calendar.SECOND, 0); cal.set(Calendar.MILLISECOND, 0)
        val endSec = cal.timeInMillis / 1000L + 86400L - 1
        cal.add(Calendar.DAY_OF_YEAR, -(days - 1))
        val startSec = cal.timeInMillis / 1000L
        try {
            log("拉取小米云端数据（最近 $days 天）…")
            val raw = MiFitness.fetchRange(context, KEYS, startSec, endSec, onLog)
            val wellness = buildWellness(raw)
            log("聚合完成：${wellness.length()} 天有数据")
            if (wellness.length() == 0) {
                return record(context, SyncOutcome(true, "云端暂无可聚合数据", 0))
            }
            val res = IntervalsSync.pushWellness(context, wellness)
            val outcome = if (res.ok) SyncOutcome(true, "已写入 intervals.icu ${wellness.length()} 天", wellness.length())
            else SyncOutcome(false, "写 intervals.icu 失败：${res.message}", 0)
            return record(context, outcome)
        } catch (t: Throwable) {
            return record(context, SyncOutcome(false, "同步失败：" + (t.message ?: t.javaClass.simpleName), 0))
        }
    }

    private fun record(context: Context, o: SyncOutcome): SyncOutcome {
        val e = prefs(context).edit()
            .putLong(K_LAST_AT, System.currentTimeMillis())
            .putString(K_LAST_RESULT, o.message)
        if (o.ok) e.putString(K_LAST_DAY, today())
        e.apply()
        return o
    }
}

/** 每天 22:00 的后台同步任务 */
class MiWellnessWorker(appContext: Context, params: WorkerParameters) : Worker(appContext, params) {
    override fun doWork(): Result {
        return try {
            MiWellnessSync.sync(applicationContext, 3)
            Result.success()
        } catch (t: Throwable) {
            Result.success()
        }
    }
}

/** WorkManager 定时：每天 22:00（本地时区）跑一次 MiWellnessWorker；系统可能因省电推迟，App 打开时会补跑 */
object MiWellnessScheduler {
    private const val NAME = "mi-wellness-daily-2200"

    fun schedule(context: Context) {
        val cal = Calendar.getInstance()
        cal.set(Calendar.HOUR_OF_DAY, 22)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        val now = System.currentTimeMillis()
        if (cal.timeInMillis <= now) cal.add(Calendar.DAY_OF_YEAR, 1)
        val delay = cal.timeInMillis - now
        val req = PeriodicWorkRequest.Builder(MiWellnessWorker::class.java, 24, TimeUnit.HOURS)
            .setInitialDelay(delay, TimeUnit.MILLISECONDS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .addTag(NAME)
            .build()
        WorkManager.getInstance(context.applicationContext)
            .enqueueUniquePeriodicWork(NAME, ExistingPeriodicWorkPolicy.KEEP, req)
    }

    fun cancel(context: Context) {
        WorkManager.getInstance(context.applicationContext).cancelUniqueWork(NAME)
    }
}
