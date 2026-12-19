package com.hypergym.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * intervals.icu 课程库 → 手环课程列表（只在手机端解析/转换，手环只存和显示）。
 *
 * 来源：intervals.icu 的「力量训练」文件夹（按名字找），只取 type == WeightTraining 的课程。
 * 要的东西只有三样：课程名、动作名、该动作的一个重量。
 *  - 只认「动作名 · …」开头、且动作名在动作表里的行（【】标题、热身、进阶、⚠、约…、括号备选 都被跳过）
 *  - 重量写范围取**下限**（60-65kg → 60）
 *  - 没写 kg / 识别不出 → 自重（0）
 *  - 组数/次数/RPE/休息 不同步
 *
 * 另外算一份「动作 → 最近最常做的重量」一起下发，供手环选动作时当默认重量。
 */
object CourseSync {

    private const val FOLDER_NAME = "力量训练"
    private const val TYPE_STRENGTH = "WeightTraining"

    data class Item(val exercise: String, val weight: Double)
    data class Course(val name: String, val items: List<Item>)

    /** 旧名 → 新名（手环动作表里已改名；旧课程/旧记录里可能还是旧名） */
    private val NAME_ALIASES = mapOf(
        "保加利亚蹲" to "保加利亚分腿蹲",
    )

    /** 手机端历史记录里的旧动作名也要能归并到新名字 */
    fun canonicalName(raw: String): String {
        val n = raw.trim()
        return if (BandExercises.groupByName.containsKey(n)) n else (NAME_ALIASES[n] ?: n)
    }

    /** 拉取并解析课程；失败抛异常（调用方保留手环原有课程） */
    fun fetchCourses(context: Context): List<Course> {
        val (fc, fb) = IntervalsSync.apiGet(context, "/api/v1/athlete/0/folders")
        if (fc !in 200..299) throw RuntimeException("读取课程文件夹失败 HTTP $fc")
        var folderId: String? = null
        try {
            val arr = JSONArray(fb)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (o.optString("name") == FOLDER_NAME) {
                    folderId = o.optString("id")
                    break
                }
            }
        } catch (t: Throwable) {
            throw RuntimeException("文件夹列表解析失败")
        }
        if (folderId.isNullOrEmpty()) throw RuntimeException("未找到「$FOLDER_NAME」文件夹")

        val (wc, wb) = IntervalsSync.apiGet(context, "/api/v1/athlete/0/folders/$folderId/workouts")
        if (wc !in 200..299) throw RuntimeException("读取课程失败 HTTP $wc")
        val out = ArrayList<Course>()
        var strengthCount = 0
        try {
            val arr = JSONArray(wb)
            for (i in 0 until arr.length()) {
                val w = arr.optJSONObject(i) ?: continue
                if (w.optString("type") != TYPE_STRENGTH) continue
                strengthCount++
                val name = w.optString("name").trim()
                val items = parseDescription(w.optString("description"))
                if (name.isNotEmpty() && items.isNotEmpty()) out.add(Course(name, items))
            }
        } catch (t: Throwable) {
            throw RuntimeException("课程列表解析失败")
        }
        // 文件夹里确实有力量课、但一门都解析不出来 → 多半是课程描述格式变了，保留手环原课程
        if (strengthCount > 0 && out.isEmpty()) {
            throw RuntimeException("力量课程解析结果为空（格式可能变了），保留原课程")
        }
        return out
    }

    /**
     * 课程描述文本 → 动作+重量 列表。
     * 只取“动作名 · …”且前面的动作名是动作表里的动作（或别名）的行；其余行忽略。
     */
    fun parseDescription(desc: String): List<Item> {
        val out = ArrayList<Item>()
        for (raw in desc.split("\n")) {
            val line = raw.trim()
            val cut = line.indexOf('·')
            if (cut <= 0) continue
            val ex = knownExercise(line.substring(0, cut).trim()) ?: continue
            val weight = parseWeightKg(line.substring(cut + 1).trim())
            out.add(Item(ex, weight))
        }
        return out
    }

    /** 动作名是否为动作表里的（支持别名映射）；不是则返回 null */
    private fun knownExercise(raw: String): String? {
        val n = raw.trim()
        if (n.isEmpty()) return null
        if (BandExercises.groupByName.containsKey(n)) return n
        val alias = NAME_ALIASES[n] ?: return null
        return if (BandExercises.groupByName.containsKey(alias)) alias else null
    }

    private val KG_RE = Regex("""(\d+(?:\.\d+)?)\s*(?:[-~–—]\s*(\d+(?:\.\d+)?))?\s*kg""", RegexOption.IGNORE_CASE)

    private fun parseWeightKg(rest: String): Double {
        val m = KG_RE.find(rest) ?: return 0.0
        return m.groupValues[1].toDoubleOrNull() ?: 0.0
    }

    /**
     * 手机端历史（最近 10 天）里每个动作「最常做的重量」：
     * 按组数统计次数；次数并列 → 取最近出现的；再并列 → 取较大的。
     * 只统计 weight > 0 的记录。
     */
    fun buildRecentWeights(days: List<TrainingDay>): Map<String, Double> {
        class Agg {
            val counts = HashMap<Double, Int>()
            val lastDate = HashMap<Double, String>()
        }
        val map = HashMap<String, Agg>()
        for (d in days.sortedBy { it.date }) {
            for (r in d.records) {
                if (r.weight <= 0.0) continue
                val ex = canonicalName(r.exercise)
                val agg = map.getOrPut(ex) { Agg() }
                agg.counts[r.weight] = (agg.counts[r.weight] ?: 0) + maxOf(1, r.sets.size)
                agg.lastDate[r.weight] = d.date
            }
        }
        val out = LinkedHashMap<String, Double>()
        for ((ex, agg) in map) {
            var bestW: Double? = null
            var bestCount = -1
            var bestDate = ""
            for ((w, c) in agg.counts) {
                val date = agg.lastDate[w] ?: ""
                if (c > bestCount ||
                    (c == bestCount && (date > bestDate || (date == bestDate && w > (bestW ?: 0.0))))
                ) {
                    bestW = w
                    bestCount = c
                    bestDate = date
                }
            }
            if (bestW != null) out[ex] = bestW
        }
        return out
    }

    /** 生成手环用的 course-sync 消息 JSON 文本 */
    fun buildMessage(courses: List<Course>, recent: Map<String, Double>): String {
        val cArr = JSONArray()
        for (c in courses) {
            val items = JSONArray()
            for (it in c.items) {
                val o = JSONObject().put("ex", it.exercise)
                o.put("wt", num(it.weight))
                items.put(o)
            }
            cArr.put(JSONObject().put("name", c.name).put("items", items))
        }
        val r = JSONObject()
        for ((k, v) in recent) r.put(k, num(v))
        return JSONObject()
            .put("type", "course-sync")
            .put("courses", cArr)
            .put("recent", r)
            .toString()
    }

    private fun num(v: Double): Any {
        val l = Math.round(v)
        return if (Math.abs(v - l) < 1e-9) l.toInt() else v
    }
}
