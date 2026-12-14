package com.hypergym.data

import android.content.Context
import org.json.JSONObject

/**
 * 「各动作历史最高重量（PR）」的持久化表。
 *
 * 为什么需要它：手机端现在只保留最近 N 次训练（其余已同步到 intervals.icu 并从手机删掉），
 * 但 PR 的定义是**全部历史**的最高重量 —— 直接按剩下的 N 天算会让 PR 变低甚至消失。
 * 所以每次裁剪前先把这些天的最高重量归并进这张表（name → 最高重量），
 * PR 卡片 / 手环的 pr-sync 都用「这张表 + 当前还在内存里的记录」合并后的结果。
 */
object PrHistory {
    private const val PREFS = "pr_history"
    private const val KEY = "best"

    fun load(context: Context): Map<String, Double> {
        val sp = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = sp.getString(KEY, "") ?: ""
        val out = LinkedHashMap<String, Double>()
        if (raw.isEmpty()) return out
        try {
            val o = JSONObject(raw)
            val it = o.keys()
            while (it.hasNext()) {
                val k = it.next()
                val v = o.optDouble(k, 0.0)
                if (v > 0) out[k] = v
            }
        } catch (t: Throwable) {
            // 坏数据就忽略，下次合并会重新写回
        }
        return out
    }

    private fun save(context: Context, map: Map<String, Double>) {
        val o = JSONObject()
        for ((k, v) in map) o.put(k, v)
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY, o.toString()).apply()
    }

    /** 把这天每条记录的重量归并进「历史最高」（weight<=0 的自重按口径不算 PR） */
    fun merge(context: Context, day: TrainingDay) {
        val map = load(context).toMutableMap()
        var changed = false
        for (r in day.records) {
            if (r.weight <= 0) continue
            val old = map[r.exercise]
            if (old == null || r.weight > old) {
                map[r.exercise] = r.weight
                changed = true
            }
        }
        if (changed) save(context, map)
    }

    fun mergeAll(context: Context, days: List<TrainingDay>) {
        val map = load(context).toMutableMap()
        var changed = false
        for (d in days) {
            for (r in d.records) {
                if (r.weight <= 0) continue
                val old = map[r.exercise]
                if (old == null || r.weight > old) {
                    map[r.exercise] = r.weight
                    changed = true
                }
            }
        }
        if (changed) save(context, map)
    }

    /** 合并「持久化的历史最高」+「当前还在内存里的记录」，得到完整 PR 表 */
    fun merged(context: Context, days: List<TrainingDay>): Map<String, Double> {
        val map = load(context).toMutableMap()
        for (d in days) {
            for (r in d.records) {
                if (r.weight <= 0) continue
                val old = map[r.exercise]
                if (old == null || r.weight > old) map[r.exercise] = r.weight
            }
        }
        return map
    }
}
