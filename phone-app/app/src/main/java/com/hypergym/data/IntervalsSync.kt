package com.hypergym.data

import android.content.Context
import android.util.Base64
import com.hypergym.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.DecimalFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 把手环同步到手机的一天训练记录，转成 intervals.icu 的「力量训练活动」并推上去。
 *
 * 规范来源：
 *  - 论坛 API 指南 https://forum.intervals.icu/t/api-access-to-intervals-icu/609
 *  - OpenAPI https://intervals.icu/api/v1/docs （Activity.strength / Exercise / Set）
 *  - API Terms https://www.intervals.icu/api-terms/ （凭证不得进公开代码，这里只存手机本地 SharedPreferences）
 *  - strength 字段写法参考 https://wavio.co/cadence/strength-format
 *
 * 数据流：
 *  - 读：GET  /api/v1/athlete/{id}/activities?oldest={date}&newest={date}   找 external_id 去重
 *  - 新建：POST /api/v1/athlete/{id}/activities/manual                      （JSON = 一条 Activity）
 *  - 更新：PUT  /api/v1/activity/{id}                                       （PUT 会整体替换 strength 的 sets）
 *
 * 字段映射（见 buildPayload）：
 *  - 一天的所有 records → 一条 type=WeightTraining 活动，external_id = hypergym-{date}
 *  - 同一动作的不同重量记录 → **合并成同一个 exercise**，每组带各自的 kg
 *  - 自重动作（weight=0）→ measure=reps，不传 kg；其余 measure=weight_reps
 *  - 动作所属部位 → category + muscles/secondary（部位兜底 + 36 个动作的精确映射）
 *  - **哑铃重量按「双手总重」记**（用户口径）→ 不设 implements，kg_lifted 直接按 重量×次数 算
 *  - volume 不传（intervals 自己按 kg×reps 算 kg_lifted）
 */
object IntervalsSync {

    private const val BASE = "https://intervals.icu"
    private const val PREFS = "intervals_sync"
    private const val KEY_API = "api_key"
    private const val KEY_ATHLETE = "athlete_id"
    private const val KEY_AUTO = "auto_sync"
    private const val KEY_SYNCED = "synced_dates"
    const val DEFAULT_ATHLETE = "0"
    private const val UA = "Mozilla/5.0 (Linux; Android 14; HyperGym) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36"

    data class Config(val apiKey: String, val athleteId: String, val auto: Boolean)

    data class SyncOutcome(val ok: Boolean, val message: String, val activityId: String? = null)

    fun loadConfig(context: Context): Config {
        val sp = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        // 优先用界面里填的（非空），否则用编进 App 的内置 key（BuildConfig，来源 phone-app/intervals.properties）
        val userKey = sp.getString(KEY_API, "") ?: ""
        val builtinKey = try { BuildConfig.INTERVALS_API_KEY } catch (t: Throwable) { "" }
        return Config(
            apiKey = userKey.ifBlank { builtinKey },
            athleteId = sp.getString(KEY_ATHLETE, DEFAULT_ATHLETE) ?: DEFAULT_ATHLETE,
            auto = sp.getBoolean(KEY_AUTO, true),
        )
    }

    /** App 是否内置了 API key（内置后界面不再需要用户输入） */
    fun hasBuiltinKey(): Boolean = try { BuildConfig.INTERVALS_API_KEY.isNotBlank() } catch (t: Throwable) { false }

    fun saveConfig(context: Context, cfg: Config) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_API, cfg.apiKey)
            .putString(KEY_ATHLETE, cfg.athleteId)
            .putBoolean(KEY_AUTO, cfg.auto)
            .apply()
    }

    /** 已经成功同步过的日期（手机端裁剪时只删这里面的旧记录，没同步过的不删） */
    fun syncedDates(context: Context): Set<String> {
        val sp = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return sp.getStringSet(KEY_SYNCED, emptySet())?.toSet() ?: emptySet()
    }

    fun markSynced(context: Context, date: String) {
        val sp = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val set = (sp.getStringSet(KEY_SYNCED, emptySet()) ?: emptySet()).toMutableSet()
        if (set.add(date)) sp.edit().putStringSet(KEY_SYNCED, set).apply()
    }

    // ---------------- 动作元数据（category / muscles / secondary） ----------------

    private data class ExMeta(val category: String, val muscles: List<String>, val secondary: List<String>)

    /**
     * 36 个动作在 intervals.icu 里的标准肌肉标签（枚举见 Exercise schema）。
     * 口径：category 按解剖学归类；muscles = 主要发力，secondary = 协同。
     * （手环的部位分组保持不变；这里只是「同步到 intervals」的翻译表。）
     */
    private val META: Map<String, ExMeta> = mapOf(
        // 胸
        "哑铃飞鸟" to ExMeta("chest", listOf("chest"), listOf("shoulders")),
        "卧推" to ExMeta("chest", listOf("chest"), listOf("triceps", "shoulders")),
        "水平胸推" to ExMeta("chest", listOf("chest"), listOf("triceps", "shoulders")),
        "坐姿飞鸟" to ExMeta("chest", listOf("chest"), listOf("shoulders")),
        "下斜胸推" to ExMeta("chest", listOf("chest"), listOf("triceps", "shoulders")),
        "双杠臂屈伸" to ExMeta("chest", listOf("chest", "triceps"), listOf("shoulders")),
        // 肩
        "哑铃推举" to ExMeta("shoulders", listOf("shoulders"), listOf("triceps")),
        "哑铃平举" to ExMeta("shoulders", listOf("shoulders"), emptyList()),
        "坐姿肩推" to ExMeta("shoulders", listOf("shoulders"), listOf("triceps")),
        "实力推" to ExMeta("shoulders", listOf("shoulders"), listOf("triceps")),
        // 背
        "哑铃划船" to ExMeta("back", listOf("lats"), listOf("traps", "biceps", "lower-back")),
        "绳索下压" to ExMeta("arms", listOf("triceps"), emptyList()),
        "高位下拉" to ExMeta("back", listOf("lats"), listOf("biceps", "traps")),
        "大剪刀" to ExMeta("back", listOf("lats"), listOf("traps")),
        "高位划船" to ExMeta("back", listOf("traps", "lats"), listOf("biceps")),
        "坐姿划船" to ExMeta("back", listOf("lats", "traps"), listOf("biceps")),
        "俯身划船" to ExMeta("back", listOf("lats", "traps"), listOf("biceps", "lower-back")),
        "杠铃划船" to ExMeta("back", listOf("lats", "traps"), listOf("biceps", "lower-back")),
        "轨道划船" to ExMeta("back", listOf("lats", "traps"), listOf("biceps")),
        "绳索面拉" to ExMeta("back", listOf("traps", "shoulders"), listOf("biceps")),
        "引体向上" to ExMeta("back", listOf("lats"), listOf("biceps")),
        // 腿
        "保加利亚分腿蹲" to ExMeta("legs", listOf("quads", "glutes"), listOf("hamstrings")),
        "哑铃提踵" to ExMeta("legs", listOf("calves"), listOf("soleus")),
        "哈克深蹲" to ExMeta("legs", listOf("quads", "glutes"), listOf("hamstrings")),
        "杠铃深蹲" to ExMeta("legs", listOf("quads", "glutes"), listOf("hamstrings", "lower-back")),
        "硬拉" to ExMeta("legs", listOf("glutes", "hamstrings", "lower-back"), listOf("traps", "quads")),
        "倒蹬" to ExMeta("legs", listOf("quads", "glutes"), listOf("hamstrings")),
        "髋外展" to ExMeta("legs", listOf("abductors"), listOf("glutes")),
        "髋内收" to ExMeta("legs", listOf("adductors"), emptyList()),
        "髋伸展" to ExMeta("legs", listOf("glutes"), listOf("hamstrings")),
        "腿弯曲" to ExMeta("legs", listOf("hamstrings"), listOf("calves")),
        "火箭推" to ExMeta("legs", listOf("quads", "glutes", "shoulders"), listOf("triceps", "hamstrings")),
        // 臂
        "哑铃弯举" to ExMeta("arms", listOf("biceps"), listOf("forearms")),
        "杠铃弯举" to ExMeta("arms", listOf("biceps"), listOf("forearms")),
        // 核心
        "卷腹" to ExMeta("abs", listOf("abs"), listOf("hip-flexors")),
        "罗马椅" to ExMeta("back", listOf("lower-back", "glutes"), listOf("hamstrings")),
        "侧桥" to ExMeta("abs", listOf("obliques", "abs"), listOf("shoulders")),
        "死虫" to ExMeta("abs", listOf("abs"), listOf("hip-flexors")),
    )

    private fun groupCategory(group: String): String = when (group) {
        "胸" -> "chest"
        "肩" -> "shoulders"
        "背" -> "back"
        "腿" -> "legs"
        "臂" -> "arms"
        "核心" -> "abs"
        else -> "full-body"
    }

    private fun metaOf(exercise: String): ExMeta {
        META[exercise]?.let { return it }
        return ExMeta(groupCategory(MuscleMap.groupOf(exercise)), emptyList(), emptyList())
    }

    private val KG = DecimalFormat("0.##")
    private val VOL = DecimalFormat("#,###.#")

    private class SetItem(val reps: Int, val weight: Double, val startMs: Long?, val doneMs: Long?)

    private val LOCAL_TZ: TimeZone = TimeZone.getTimeZone("Asia/Shanghai")

    private fun localDateTime(ms: Long): String {
        val f = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US)
        f.timeZone = LOCAL_TZ
        return f.format(Date(ms))
    }

    /**
     * 把一天的训练记录转成 intervals.icu 的 Activity JSON。
     * 有 session 时：活动落在真实开始时间、带时长/平均最大心率、每组带 start_at/done_at/rest_end_at。
     */
    fun buildPayload(day: TrainingDay): JSONObject {
        val session = day.session?.takeIf { it.startMs > 0L && it.endMs > it.startMs }
        val sStart = session?.startMs ?: 0L
        // 同名动作合并：保持首次出现顺序，每组记住自己的重量与时间戳
        val byEx = LinkedHashMap<String, MutableList<SetItem>>()
        for (r in day.records) {
            val list = byEx.getOrPut(r.exercise) { mutableListOf() }
            for (s in r.sets) list.add(SetItem(s.reps, r.weight, s.startMs, s.doneMs))
        }

        val exercises = JSONArray()
        val groupsPresent = LinkedHashMap<String, MutableList<String>>()
        val timedSets = ArrayList<Triple<JSONObject, Long, Long>>()
        for ((name, sets) in byEx) {
            val allBodyweight = sets.all { it.weight <= 0.0 }
            val meta = metaOf(name)
            val jSets = JSONArray()
            var exVol = 0.0
            for (st in sets) {
                val o = JSONObject().put("reps", st.reps)
                if (!allBodyweight) o.put("kg", st.weight)
                val stStart = st.startMs
                val stDone = st.doneMs
                if (session != null && stStart != null && stDone != null &&
                    stStart >= sStart && stDone >= stStart
                ) {
                    o.put("start_at", ((stStart - sStart) / 1000L).toInt())
                    o.put("done_at", ((stDone - sStart) / 1000L).toInt())
                    timedSets.add(Triple(o, stStart, stDone))
                }
                jSets.put(o)
                exVol += st.weight * st.reps
            }
            val ex = JSONObject()
                .put("name", name)
                .put("external_id", name)
                .put("measure", if (allBodyweight) "reps" else "weight_reps")
                .put("category", meta.category)
                .put("sets", jSets)
            if (meta.muscles.isNotEmpty()) ex.put("muscles", JSONArray(meta.muscles))
            if (meta.secondary.isNotEmpty()) ex.put("secondary", JSONArray(meta.secondary))
            exercises.put(ex)

            // 描述里按手环的部位分组（与手机 App 的显示一致）；同一动作跨重量分段写清
            val g = MuscleMap.groupOf(name)
            val segs = LinkedHashMap<String, MutableList<String>>()
            for (st in sets) {
                val wtText = if (st.weight <= 0.0) "自重" else KG.format(st.weight) + "kg"
                segs.getOrPut(wtText) { mutableListOf() }.add(st.reps.toString())
            }
            val body = segs.entries.joinToString(" · ") { (wt, repsList) ->
                "$wt × " + repsList.joinToString(",")
            }
            val volText = if (allBodyweight) "" else "（" + VOL.format(exVol) + "kg）"
            groupsPresent.getOrPut(g) { mutableListOf() }.add("$name · $body$volText")
        }

        // 休息到下一组（任意动作）开始：rest_end_at = 下一组的开始时刻（从活动开始算的秒数）
        if (session != null && timedSets.isNotEmpty()) {
            timedSets.sortBy { it.second }
            for (i in 0 until timedSets.size - 1) {
                val nextStart = timedSets[i + 1].second
                if (nextStart >= timedSets[i].third) {
                    timedSets[i].first.put("rest_end_at", ((nextStart - sStart) / 1000L).toInt())
                }
            }
        }

        val names = LinkedHashMap<String, String>()
        for (gr in MuscleMap.groups) {
            if (groupsPresent.containsKey(gr.name)) names[gr.name] = gr.name
        }
        for (k in groupsPresent.keys) if (!names.containsKey(k)) names[k] = k

        val desc = StringBuilder()
        for (g in names.keys) {
            desc.append("【").append(displayGroup(g)).append("】\n")
            for (line in groupsPresent[g] ?: emptyList()) desc.append(line).append("\n")
        }
        val totalSets = byEx.values.sumOf { it.size }
        desc.append("——\n总容量 ").append(VOL.format(day.totalVolume()))
            .append(" kg · ").append(byEx.size).append(" 个动作 · ").append(totalSets).append(" 组 · ").append(day.date)

        val groupLabel = names.keys.joinToString("/") { displayGroup(it) }
        val title = if (groupLabel.isEmpty()) "力量训练 ${day.date}" else "力量训练 · $groupLabel"
        val strength = JSONObject().put("exercises", exercises)
        val out = JSONObject()
            .put("type", "WeightTraining")
            .put("name", title)
            .put("start_date_local", if (session != null) localDateTime(session.startMs) else "${day.date}T00:00:00")
            .put("description", desc.toString())
            .put("external_id", "hypergym-${day.date}")
            .put("strength", strength)
        if (session != null) {
            val dur = ((session.endMs - session.startMs) / 1000L).toInt()
            out.put("moving_time", dur)
            out.put("elapsed_time", dur)
            val hr = session.hr.filter { it.bpm > 0 }
            if (hr.isNotEmpty()) {
                out.put("average_heartrate", Math.round(hr.sumOf { it.bpm }.toDouble() / hr.size).toInt())
                out.put("max_heartrate", hr.maxOf { it.bpm })
            }
        }
        return out
    }

    /**
     * 整场心率流：[{type:"time",data:[秒…]}, {type:"heartrate",data:[bpm…]}]，
     * 用于 PUT /api/v1/activity/{id}/streams。老记录没有 session/hr → null。
     */
    fun buildStreams(day: TrainingDay): JSONArray? {
        val session = day.session?.takeIf { it.startMs > 0L && it.endMs > it.startMs } ?: return null
        val pts = session.hr.filter { it.bpm > 0 && it.tMs >= session.startMs }.sortedBy { it.tMs }
        if (pts.isEmpty()) return null
        val elapsed = ((session.endMs - session.startMs) / 1000L).toInt()
        if (elapsed <= 0) return null
        // 原始心率采样约 15 秒一个点；intervals.icu 推荐 1 秒一个点 → 线性插值重采样到 1 秒
        val sam = ArrayList<Pair<Int, Int>>()
        for (p in pts) {
            val s = ((p.tMs - session.startMs) / 1000L).toInt().coerceIn(0, elapsed)
            if (sam.isNotEmpty() && sam[sam.size - 1].first == s) {
                sam[sam.size - 1] = s to p.bpm
            } else {
                sam.add(s to p.bpm)
            }
        }
        val vals = IntArray(elapsed + 1)
        var k = 0
        for (s in 0..elapsed) {
            while (k + 1 < sam.size && sam[k + 1].first <= s) k++
            val cur = sam[k]
            if (s <= cur.first || k + 1 >= sam.size) {
                vals[s] = cur.second
            } else {
                val next = sam[k + 1]
                val span = (next.first - cur.first).coerceAtLeast(1)
                val f = (s - cur.first).toDouble() / span
                vals[s] = Math.round(cur.second + (next.second - cur.second) * f).toInt()
            }
        }
        val jTimes = JSONArray()
        for (s in 0..elapsed) jTimes.put(s)
        val jVals = JSONArray()
        for (v in vals) jVals.put(v)
        return JSONArray()
            .put(JSONObject().put("type", "time").put("data", jTimes))
            .put(JSONObject().put("type", "heartrate").put("data", jVals))
    }

    private fun displayGroup(name: String): String = name

    private fun base64(s: String): String =
        Base64.encodeToString(s.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)

    private fun authHeader(apiKey: String): String = "Basic " + base64("API_KEY:$apiKey")

    /** HTTP 请求，返回 (httpCode, body)；网络异常返回 code=-1 与异常信息 */
    private fun request(method: String, urlStr: String, apiKey: String, body: String? = null): Pair<Int, String> {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 15000
                readTimeout = 30000
                setRequestProperty("Authorization", authHeader(apiKey))
                setRequestProperty("User-Agent", UA)
                setRequestProperty("Accept", "application/json")
                if (body != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
            }
            if (body != null) {
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            code to text
        } catch (t: Throwable) {
            -1 to (t.message ?: t.javaClass.simpleName)
        } finally {
            conn?.disconnect()
        }
    }

    private fun findActivityId(date: String, externalId: String, apiKey: String, athleteId: String): Pair<Boolean, String?> {
        val (code, body) = request(
            "GET",
            "$BASE/api/v1/athlete/$athleteId/activities?oldest=$date&newest=$date",
            apiKey,
        )
        if (code !in 200..299) return false to null
        return try {
            val arr = JSONArray(body)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (o.optString("external_id") == externalId) {
                    return true to o.optString("id").takeIf { it.isNotEmpty() }
                }
            }
            true to null
        } catch (t: Throwable) {
            false to null
        }
    }

    /**
     * 同一天有多场时，按场次切开：每场带自己的 session（开始/结束/心率）各成一个活动。
     * 每组按 startMs 归属场次（落在 [start,end] 内）；没有时间戳的组归第一场；窗口外的找最近场次。
     * 返回 (原场次下标, 该场的 day)。一天只有一场 / 没有场次 → 原样返回 (0, day)，行为与之前一致。
     */
    private fun splitBySessions(day: TrainingDay): List<Pair<Int, TrainingDay>> {
        val sessions = day.sessions.filter { it.startMs > 0L && it.endMs > it.startMs }.sortedBy { it.startMs }
        if (sessions.size <= 1) return listOf(0 to day)
        val buckets = Array(sessions.size) { ArrayList<ExerciseRecord>() }
        for (r in day.records) {
            val grouped = Array(sessions.size) { ArrayList<SetRecord>() }
            for (st in r.sets) grouped[indexOfSession(st, sessions)].add(st)
            for (i in sessions.indices) if (grouped[i].isNotEmpty()) buckets[i].add(r.copy(sets = grouped[i]))
        }
        val out = ArrayList<Pair<Int, TrainingDay>>()
        for (i in sessions.indices) {
            if (buckets[i].isEmpty()) continue
            out.add(i to TrainingDay(day.date, buckets[i].toList(), day.rawJson, listOf(sessions[i])))
        }
        return if (out.isEmpty()) listOf(0 to day) else out
    }

    private fun indexOfSession(st: SetRecord, sessions: List<SessionInfo>): Int {
        val t = st.startMs ?: return 0
        for (i in sessions.indices) {
            if (t >= sessions[i].startMs && t <= sessions[i].endMs) return i
        }
        var best = 0
        var bestD = Long.MAX_VALUE
        for (i in sessions.indices) {
            val d = when {
                t < sessions[i].startMs -> sessions[i].startMs - t
                t > sessions[i].endMs -> t - sessions[i].endMs
                else -> 0L
            }
            if (d < bestD) { bestD = d; best = i }
        }
        return best
    }

    private fun sliceExternalId(date: String, sessionIndex: Int): String =
        if (sessionIndex == 0) "hypergym-$date" else "hypergym-$date-${sessionIndex + 1}"

    /**
     * 同步一天：当天已有 external_id 的活动就 PUT 更新，否则 POST 新建；有 session/HR 时再挂心率流。
     * 同一天多场 → 每场一个活动：第 1 场仍用 hypergym-{date}（更新原来的那条），
     * 第 2 场起用 hypergym-{date}-2、-3 …（各自新建/更新，心率/时间线分开显示）。
     */
    fun syncDay(day: TrainingDay, apiKey: String, athleteId: String): SyncOutcome {
        val cfgAthlete = athleteId.ifBlank { DEFAULT_ATHLETE }
        val slices = splitBySessions(day)
        if (slices.size <= 1) {
            val (i, sl) = slices.firstOrNull() ?: (0 to day)
            return syncSlice(sl, sliceExternalId(day.date, i), cfgAthlete, apiKey)
        }
        var okCount = 0
        var firstFailure: String? = null
        for ((i, sl) in slices) {
            val res = syncSlice(sl, sliceExternalId(day.date, i), cfgAthlete, apiKey)
            if (res.ok) okCount++ else if (firstFailure == null) firstFailure = res.message
        }
        return if (okCount == slices.size) {
            SyncOutcome(true, "同一天 ${slices.size} 场，全部同步成功（已按场次拆开）", null)
        } else {
            SyncOutcome(false, "同一天 ${slices.size} 场，成功 $okCount 场；失败：${firstFailure ?: "?"}", null)
        }
    }

    /** 同步单独一场（或没有场次的老记录）：payload 的 external_id 由调用方指定 */
    private fun syncSlice(day: TrainingDay, externalId: String, cfgAthlete: String, apiKey: String): SyncOutcome {
        val payload = buildPayload(day).put("external_id", externalId)
        val (lookupOk, existingId) = findActivityId(day.date, externalId, apiKey, cfgAthlete)
        if (!lookupOk) return SyncOutcome(false, "查询当天活动失败（网络或鉴权）")

        var activityId: String? = null
        val msg: String
        if (existingId != null) {
            val (code, body) = request("PUT", "$BASE/api/v1/activity/$existingId", apiKey, payload.toString())
            if (code !in 200..299) return SyncOutcome(false, "HTTP $code " + body.take(120))
            activityId = existingId
            msg = "已更新"
        } else {
            val (code, body) = request("POST", "$BASE/api/v1/athlete/$cfgAthlete/activities/manual", apiKey, payload.toString())
            if (code !in 200..299) return SyncOutcome(false, "HTTP $code " + body.take(120))
            activityId = try { JSONObject(body).optString("id", "") } catch (t: Throwable) { "" }
            msg = "已新建"
        }

        // 有整场心率 → 挂心率流（time + heartrate）
        val streams = buildStreams(day)
        if (activityId.isNullOrEmpty() || streams == null) {
            return SyncOutcome(true, msg, activityId?.takeIf { it.isNotEmpty() })
        }
        val (sc, sb) = request("PUT", "$BASE/api/v1/activity/$activityId/streams", apiKey, streams.toString())
        if (sc !in 200..299) {
            return SyncOutcome(true, "$msg（心率流上传失败 HTTP $sc：" + sb.take(80) + "）", activityId)
        }
        // 给每组写一个 WORK 段、组间写 RECOVERY 段（时间线里就能看到每组用时/休息 + 每段平均心率）
        val laps = buildSetIntervals(day)
        if (laps == null) return SyncOutcome(true, "$msg + 心率流", activityId)
        val (ic, ib) = request("PUT", "$BASE/api/v1/activity/$activityId/intervals", apiKey, laps.toString())
        return if (ic in 200..299) SyncOutcome(true, "$msg + 心率流 + 组时间线", activityId)
        else SyncOutcome(true, "$msg + 心率流（组时间线失败 HTTP $ic：" + ib.take(60) + "）", activityId)
    }

    /**
     * 把每组（WORK）和组间空档（RECOVERY）写成 intervals 的分段（laps）：
     * 网站「时间线」就能看到每组用时、组间休息时长，以及每段的平均心率。
     * 时间流已是 1 秒一个点，所以 start_index/end_index 就是秒数，精确到 1 秒。
     */
    private fun buildSetIntervals(day: TrainingDay): JSONArray? {
        val session = day.session?.takeIf { it.startMs > 0L && it.endMs > it.startMs } ?: return null
        val elapsed = ((session.endMs - session.startMs) / 1000L).toInt()
        if (elapsed <= 0) return null
        val sStart = session.startMs
        class S(val name: String, val startSec: Int, val doneSec: Int)
        val sets = ArrayList<S>()
        for (r in day.records) {
            for (st in r.sets) {
                val a = st.startMs ?: continue
                val b = st.doneMs ?: continue
                if (a < sStart || b < a) continue
                val sa = ((a - sStart) / 1000L).toInt().coerceIn(0, elapsed)
                val sb = ((b - sStart) / 1000L).toInt().coerceIn(0, elapsed)
                if (sb > sa) sets.add(S(r.exercise, sa, sb))
            }
        }
        if (sets.isEmpty()) return null
        sets.sortBy { it.startSec }
        val ordinal = HashMap<String, Int>()
        val out = JSONArray()
        var prevDone = 0
        for (s in sets) {
            var si = maxOf(s.startSec, prevDone)
            if (si >= elapsed) break
            var ei = minOf(elapsed, maxOf(s.doneSec, si + 1))
            if (ei <= si) break
            // 上一组结束到这一组开始之间的空档 = 休息（不重叠）
            if (prevDone < si) {
                out.put(
                    JSONObject()
                        .put("start_index", prevDone)
                        .put("end_index", si)
                        .put("start_time", prevDone)
                        .put("end_time", si)
                        .put("type", "RECOVERY")
                        .put("label", "休息")
                )
            }
            val no = (ordinal[s.name] ?: 0) + 1
            ordinal[s.name] = no
            out.put(
                JSONObject()
                    .put("start_index", si)
                    .put("end_index", ei)
                    .put("start_time", si)
                    .put("end_time", ei)
                    .put("type", "WORK")
                    .put("label", "${s.name} 组$no")
            )
            prevDone = ei
        }
        return if (out.length() > 0) out else null
    }

    /**
     * 用本机配置的 API key 做一次 GET（给课程同步读文件夹/课程用）。
     * [path] 形如 "/api/v1/athlete/0/folders"。
     */
    fun apiGet(context: Context, path: String): Pair<Int, String> {
        val cfg = loadConfig(context)
        if (cfg.apiKey.isBlank()) return -1 to "未配置 API key"
        return request("GET", BASE + path, cfg.apiKey)
    }

    /**
     * 写 intervals.icu 的 Wellness（按天，JSON 数组）：
     * `PUT /api/v1/athlete/{id}/wellness-bulk`，只更新传入的字段，其余保持原样。
     * 数组里每项必须带 `id` = 日期（yyyy-MM-dd）。
     */
    fun pushWellness(context: android.content.Context, wellness: JSONArray): SyncOutcome {
        val cfg = loadConfig(context)
        if (cfg.apiKey.isBlank()) return SyncOutcome(false, "未配置 API key")
        val athlete = cfg.athleteId.ifBlank { DEFAULT_ATHLETE }
        val (code, body) = request(
            "PUT",
            "$BASE/api/v1/athlete/$athlete/wellness-bulk",
            cfg.apiKey,
            wellness.toString(),
        )
        return if (code in 200..299) SyncOutcome(true, "已写入 ${wellness.length()} 天")
        else SyncOutcome(false, "HTTP $code " + body.take(160))
    }
}
