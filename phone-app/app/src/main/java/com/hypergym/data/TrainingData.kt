package com.hypergym.data

import org.json.JSONArray
import org.json.JSONObject

/**
 * 力量训练数据模型（与手环 payload 一一对应）
 *
 * 手环 → 手机 JSON 协议（v1.0.61）:
 * {
 *   "type": "training-records",
 *   "date": "2026-08-15",
 *   "records": [
 *     { "exercise": "杠铃卧推", "weight": 60, "sets": [ { "set": 1, "reps": 8, "volume": 480 } ] }
 *   ]
 * }
 */

data class SetRecord(
    val set: Int,
    val reps: Int,
    val volume: Double,
    /** 这一组开始的时间（绝对毫秒时间戳，手环 v1.0.74 起有；老数据为 null） */
    val startMs: Long? = null,
    /** 这一组点「确定」的时间（绝对毫秒时间戳） */
    val doneMs: Long? = null
)

/** 整场心率采样点（绝对毫秒时间戳 + 心率 bpm） */
data class HrPoint(val tMs: Long, val bpm: Int)

/** 一次力量训练的整场信息（开始=第一次添加动作；结束=点「结束」） */
data class SessionInfo(
    val startMs: Long,
    val endMs: Long,
    val hr: List<HrPoint>
)

data class ExerciseRecord(
    val exercise: String,
    val weight: Double,
    val sets: List<SetRecord>
)

data class TrainingDay(
    val date: String,        // "YYYY-MM-DD"，存储层以它做主键去重
    val records: List<ExerciseRecord>,
    val rawJson: String,     // 原始行，落盘/重写时原样使用
    val session: SessionInfo? = null
) {
    fun totalVolume(): Double = records.sumOf { ex -> ex.sets.sumOf { it.volume } }
    fun totalSets(): Int = records.sumOf { it.sets.size }
    fun exerciseCount(): Int = records.size
}

object TrainingParser {

    /** 解析手环消息；不是 training-records 或结构非法时返回 null */
    fun parse(text: String): TrainingDay? {
        val obj = try {
            JSONObject(text)
        } catch (t: Throwable) {
            return null
        }
        if (obj.optString("type") != "training-records") return null
        val date = obj.optString("date", "").trim()
        if (date.isEmpty()) return null

        val records = mutableListOf<ExerciseRecord>()
        val arr = obj.optJSONArray("records")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val e = arr.optJSONObject(i) ?: continue
                val sets = mutableListOf<SetRecord>()
                val setsArr = e.optJSONArray("sets")
                if (setsArr != null) {
                    for (j in 0 until setsArr.length()) {
                        val s = setsArr.optJSONObject(j) ?: continue
                        sets.add(
                            SetRecord(
                                set = s.optInt("set", j + 1),
                                reps = s.optInt("reps", 0),
                                volume = s.optDouble("volume", 0.0),
                                startMs = s.optLong("start", 0L).takeIf { it > 0L },
                                doneMs = s.optLong("done", 0L).takeIf { it > 0L }
                            )
                        )
                    }
                }
                records.add(
                    ExerciseRecord(
                        exercise = e.optString("exercise", "未命名动作"),
                        weight = e.optDouble("weight", 0.0),
                        sets = sets
                    )
                )
            }
        }
        return TrainingDay(date, records, text, parseSession(obj))
    }

    /** { session: { start, end, hr: [[tMs,bpm], ...] } }（老数据没有 → null） */
    private fun parseSession(obj: JSONObject): SessionInfo? {
        val se = obj.optJSONObject("session") ?: return null
        val start = se.optLong("start", 0L)
        val end = se.optLong("end", 0L)
        if (start <= 0L || end <= 0L) return null
        val hr = mutableListOf<HrPoint>()
        val arr = se.optJSONArray("hr")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val p = arr.optJSONArray(i) ?: continue
                val t = p.optLong(0, 0L)
                val v = p.optInt(1, 0)
                if (t >= 0L && v > 0) {
                    // 手环发来的是「相对整场开始的秒数」（v1.0.74，0 秒也要保留）；兼容毫秒时间戳
                    val tMs = if (t < 1_000_000_000_000L) start + t * 1000L else t
                    hr.add(HrPoint(tMs, v))
                }
            }
        }
        return SessionInfo(start, end, hr)
    }
}

/**
 * 同一天多次收到数据时的合并规则。
 *
 * 背景：手环发送的是「**当天全部累计记录**」（`index.ux` 的 `_sendDayRecords` 直接取
 * `int_records[date]`），不是增量。所以同一天可能先后收到多份快照，必须合并而不是覆盖。
 *
 * 合并以 **(动作名, 重量)** 为键：
 *  - payload 里出现的键 → 用 payload 的组**替换**旧条目
 *    （手环对同一个键发的是它累计之后的完整组列表，所以「替换」等价于「累加」）
 *  - payload 里没有的键 → **原样保留**
 *
 * 这样两种诉求同时成立：
 *  - 「先发 7 个动作、再发 3 个动作」→ 得到 10 个动作（**累加**）
 *  - 「同一天重复发同一份」→ 结果不变（**幂等**，不会翻倍成 14 个）
 */
object TrainingMerger {

    private fun keyOf(r: ExerciseRecord): Pair<String, Double> = r.exercise to r.weight

    /**
     * 同一个键（动作 + 重量）下的组合并：**多重集合并**。
     *
     * 保留 [base] 原有顺序，再把 [incoming] 里"多出来的"组按原顺序追加到后面，最后统一重新编号。
     * 判断"是不是同一组"用 (次数, 容量) 组合——因为手环对同一键发的永远是它累计之后的完整组列表：
     *
     *  - 手环正常（发来的是超集）→ 结果恰好等于 incoming，不会多也不会少
     *  - 重复发送同一份 → incoming 的组都被匹配掉，结果不变（**幂等**）
     *  - 手环中途丢了数据（发来的比手机上少）→ 手机上已有的组**不会被吃掉**，只把新增的追加进来
     *  - 同一次训练里做了几组完全相同的数据 → 按"份数"匹配，不会误删也不会重复
     */
    private fun unionSets(base: List<SetRecord>, incoming: List<SetRecord>): List<SetRecord> {
        val used = BooleanArray(base.size)
        val out = base.toMutableList()
        for (s in incoming) {
            var idx = -1
            for (i in base.indices) {
                if (!used[i] && base[i].reps == s.reps && base[i].volume == s.volume) {
                    idx = i
                    break
                }
            }
            if (idx >= 0) {
                used[idx] = true
                val b = base[idx]
                // 同一组：老数据没时间而新数据带了 → 用新的；都有则优先新数据的
                if (s.startMs != null && (b.startMs == null || b.startMs != s.startMs || b.doneMs != s.doneMs)) {
                    out[idx] = b.copy(startMs = s.startMs, doneMs = s.doneMs)
                }
            } else {
                out.add(s)                // 这是新增的组
            }
        }
        return out.mapIndexed { i, s -> s.copy(set = i + 1) }
    }

    /**
     * 把 [incoming] 合并进 [base]。
     * [base] 为 null 或日期不同时直接返回 [incoming]——保留手环原始行，不做任何改写。
     */
    fun merge(base: TrainingDay?, incoming: TrainingDay): TrainingDay {
        if (base == null || base.date != incoming.date) return incoming

        // LinkedHashMap 保证顺序：先放原有条目（顺序不变），被合并的键留在原位
        val merged = LinkedHashMap<Pair<String, Double>, ExerciseRecord>()
        for (r in base.records) merged[keyOf(r)] = r
        for (r in incoming.records) {
            val k = keyOf(r)
            val old = merged[k]
            merged[k] = if (old == null) r else r.copy(sets = unionSets(old.sets, r.sets))
        }

        val folded = TrainingDay(incoming.date, merged.values.toList(), incoming.rawJson, incoming.session ?: base.session)
        // 落盘用的 rawJson 必须换成「合并后的完整快照」，
        // 否则 persistAll 重写分片时会把当天只剩最后一次收到的部分数据写出去
        return folded.copy(rawJson = toJson(folded))
    }

    /** 序列化成与手环 payload 一致的一行 JSON（每天一行完整快照） */
    fun toJson(day: TrainingDay): String {
        val recordsArr = JSONArray()
        for (ex in day.records) {
            val setsArr = JSONArray()
            for (s in ex.sets) {
                val o = JSONObject()
                    .put("set", s.set)
                    .put("reps", s.reps)
                    .put("volume", s.volume)
                if (s.startMs != null) o.put("start", s.startMs)
                if (s.doneMs != null) o.put("done", s.doneMs)
                setsArr.put(o)
            }
            recordsArr.put(
                JSONObject()
                    .put("exercise", ex.exercise)
                    .put("weight", ex.weight)
                    .put("sets", setsArr)
            )
        }
        val out = JSONObject()
            .put("type", "training-records")
            .put("date", day.date)
            .put("records", recordsArr)
        day.session?.let { se ->
            val hr = JSONArray()
            for (p in se.hr) hr.put(JSONArray().put(p.tMs).put(p.bpm))
            out.put(
                "session",
                JSONObject()
                    .put("start", se.startMs)
                    .put("end", se.endMs)
                    .put("hr", hr)
            )
        }
        return out.toString()
    }
}
