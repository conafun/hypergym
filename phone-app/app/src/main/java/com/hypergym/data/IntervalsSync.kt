package com.hypergym.data

import android.content.Context
import android.util.Base64
import com.hypergym.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.DecimalFormat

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
        "保加利亚蹲" to ExMeta("legs", listOf("quads", "glutes"), listOf("hamstrings")),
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

    /**
     * 把一天的训练记录转成 intervals.icu 的 Activity JSON。
     * 纯函数（不碰网络），方便先 dry-run 看输出。
     */
    fun buildPayload(day: TrainingDay): JSONObject {
        // 同名动作合并：保持首次出现顺序，每组记住自己的重量
        val byEx = LinkedHashMap<String, MutableList<Pair<Int, Double>>>()
        for (r in day.records) {
            val list = byEx.getOrPut(r.exercise) { mutableListOf() }
            for (s in r.sets) list.add(s.reps to r.weight)
        }

        val exercises = JSONArray()
        val groupsPresent = LinkedHashMap<String, MutableList<String>>()
        for ((name, sets) in byEx) {
            val allBodyweight = sets.all { it.second <= 0.0 }
            val meta = metaOf(name)
            val jSets = JSONArray()
            var exVol = 0.0
            for ((reps, weight) in sets) {
                val o = JSONObject().put("reps", reps)
                if (!allBodyweight) o.put("kg", weight)
                jSets.put(o)
                exVol += weight * reps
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
            for ((reps, w) in sets) {
                val wtText = if (w <= 0.0) "自重" else KG.format(w) + "kg"
                segs.getOrPut(wtText) { mutableListOf() }.add(reps.toString())
            }
            val body = segs.entries.joinToString(" · ") { (wt, repsList) ->
                "$wt × " + repsList.joinToString(",")
            }
            val volText = if (allBodyweight) "" else "（" + VOL.format(exVol) + "kg）"
            groupsPresent.getOrPut(g) { mutableListOf() }.add("$name · $body$volText")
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
        return JSONObject()
            .put("type", "WeightTraining")
            .put("name", title)
            .put("start_date_local", "${day.date}T00:00:00")
            .put("description", desc.toString())
            .put("external_id", "hypergym-${day.date}")
            .put("strength", strength)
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

    /** 同步一天：当天已有 external_id 的活动就 PUT 更新，否则 POST 新建 */
    fun syncDay(day: TrainingDay, apiKey: String, athleteId: String): SyncOutcome {
        val cfgAthlete = athleteId.ifBlank { DEFAULT_ATHLETE }
        val payload = buildPayload(day)
        val externalId = payload.getString("external_id")

        val (lookupOk, existingId) = findActivityId(day.date, externalId, apiKey, cfgAthlete)
        if (!lookupOk) return SyncOutcome(false, "查询当天活动失败（网络或鉴权）")

        return if (existingId != null) {
            val (code, body) = request("PUT", "$BASE/api/v1/activity/$existingId", apiKey, payload.toString())
            if (code in 200..299) SyncOutcome(true, "已更新", existingId)
            else SyncOutcome(false, "HTTP $code " + body.take(120))
        } else {
            val (code, body) = request("POST", "$BASE/api/v1/athlete/$cfgAthlete/activities/manual", apiKey, payload.toString())
            if (code in 200..299) {
                val id = try { JSONObject(body).optString("id", "") } catch (t: Throwable) { "" }
                SyncOutcome(true, "已新建", id.takeIf { it.isNotEmpty() })
            } else {
                SyncOutcome(false, "HTTP $code " + body.take(120))
            }
        }
    }
}
