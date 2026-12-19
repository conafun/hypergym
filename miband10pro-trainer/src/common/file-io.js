import file from '@system.file'

var STORAGE_PATH = 'internal://files/training_data.json'
var DRAFT_PATH = 'internal://files/training_draft.json'
var OPS_PATH = 'internal://files/training_ops.log'

/**
 * 手环上**只保留最近 N 次训练记录**（一次训练 = 一个日期）。
 *
 * 为什么：手环上这份数据只是「最近的查看窗口」，完整历史都在手机里
 * （手机按 date 主键保存全部记录、从不裁剪）。留着全部历史会让两件事随使用次数线性变慢：
 *  1. 启动时 `_buildLog()` 把全部历史摊平成渲染项 —— 屏3 的 `for` 会把每一行都实例化成节点
 *     （一年 ≈ 2400 项 ≈ 7000 个节点，手环上实打实地卡）；
 *  2. 每次保存都要把整份 JSON 序列化 + 覆写（一年 ≈ 285 KB，每次点「结束」都写一遍）。
 * 裁到 7 次之后，文件约 6 KB、渲染项约 47 条，**启动与保存都变成常数级**。
 *
 * 裁剪规则：日期升序排，超出 N 个的最老日期整条删掉（就地改传进来的对象，
 * 调用方手里的 `int_records` 是同一个引用，界面自然跟着更新）。
 * **不做「已发送」判断** —— 用户每次练完都会及时与手机互传，超期的早就传走了。
 */
var KEEP_SESSIONS = 7

function pruneOldSessions(records, sessions) {
  var dates = Object.keys(records)
  var drop = 0
  if (dates.length > KEEP_SESSIONS) {
    dates.sort()
    drop = dates.length - KEEP_SESSIONS
    for (var i = 0; i < drop; i++) {
      delete records[dates[i]]
      if (sessions) delete sessions[dates[i]]
    }
    console.log('[file-io] 已裁剪 ' + drop + ' 次旧记录（保留最近 ' + KEEP_SESSIONS + ' 次）：' +
      dates.slice(0, drop).join(', '))
  }
  // session（整场时间 + 心率）跟记录同生共死：没有对应记录日期的 session 也删掉
  if (sessions && typeof sessions === 'object') {
    for (var k in sessions) if (!records[k]) delete sessions[k]
  }
  return drop
}

/**
 * 「文件读到了但解析不了」的保护位。
 *
 * 背景：保存是**全量覆盖写**（writeText 覆盖整个文件）。原来的实现在解析失败时
 * 用空 catch 吞掉异常、把结果当成「没有记录」，于是内存里变成空库；用户下一次
 * 正常点「结束」，就把磁盘上那份（可能只是坏了一部分、仍然可以抢救的）数据
 * 整份覆盖成「内容为空」的完好文件 —— 数据就此永久丢失。
 *
 * 所以这里做两件事：
 *  1. 解析失败时明确记录 `readBroken = true`（并打日志），不再假装是空库；
 *  2. 只要 `readBroken` 为真，**拒绝任何保存**。宁可这一次保存失败（界面会提示
 *     「保存失败」），也绝不覆盖原文件。重启应用后该标志自然复位。
 *
 * 注意：「文件不存在」（首次使用）不算损坏 —— 那种情况返回空库是正确的。
 */
var readBroken = false

/**
 * 内存里已知的 PR 表（动作名 → 手机下发的 PR 重量）。
 *
 * 它只是**兜底缓存**：`saveData` 在调用方没带 `prs` 时用它，避免某个只关心训练记录的
 * 保存点不小心把磁盘上的 PR 表抹掉（这个文件是全量覆盖写）。
 */
var cachedPrs = null

/** 内存里已知的 sessions（日期 → {start, end, hr}）兜底缓存，同上 */
var cachedSessions = null

/** 内存里已知的课程列表（手机下发）兜底缓存，同上 */
var cachedCourses = null

/** 内存里已知的「动作 → 最近最常做的重量」兜底缓存，同上 */
var cachedRecent = null

/** 「PR 表为空」时返回空对象，调用方不必再判空 */
function normalizePrs(raw) {
  if (!raw || typeof raw !== 'object') return {}
  var out = {}
  var keys = Object.keys(raw)
  for (var i = 0; i < keys.length; i++) {
    var v = raw[keys[i]]
    if (typeof v === 'number' && isFinite(v) && v > 0) out[keys[i]] = v
  }
  return out
}

/** 读回训练记录 + PR 表；回调参数 { records, prs }，两者都保证是对象 */
function readData(callback) {
  file.readText({
    uri: STORAGE_PATH,
    success: function(res) {
      var parsed
      try {
        parsed = JSON.parse(res.text)
      } catch (e) {
        readBroken = true
        console.log('[file-io] 训练数据解析失败，已进入保护模式（本次运行内禁止保存）: ' +
          (e && e.message ? e.message : e))
        callback({ records: {}, prs: {} })
        return
      }
      cachedPrs = normalizePrs(parsed && parsed.prs)
      var records = (parsed && parsed.records) || {}
      var sessions = (parsed && parsed.sessions) || {}
      cachedSessions = sessions
      var courses = (parsed && parsed.courses) || []
      var recent = (parsed && parsed.recent) || {}
      cachedCourses = courses
      cachedRecent = recent
      // 启动就裁一次：上次运行攒下的旧记录不必等到下次保存才清
      pruneOldSessions(records, sessions)
      callback({
        records: records,
        prs: cachedPrs,
        sessions: sessions,
        courses: courses,
        recent: recent
      })
    },
    fail: function() {
      // 文件不存在（首次使用）或读取失败：按空库处理。
      // 这里不置 readBroken —— 读取失败时后续保存仍会尝试写入，
      // 而写入本身若失败会走 callback(false)，不会造成静默覆盖。
      cachedSessions = {}
      cachedCourses = []
      cachedRecent = {}
      callback({ records: {}, prs: {}, sessions: {}, courses: [], recent: {} })
    }
  })
}

/**
 * 全量写回训练记录 + PR 表。
 *
 * `version` 由 1 升到 2（新增 `prs` 字段）。老文件里没有 `prs`，读出来就是空表 ——
 * 这正好让「手环上没有 PR 数据」这种情况（升级前就存在的文件、或重装 rpk）自动成立，
 * 手机上每次都是全量下发，于是首屏自然就补齐了，不需要额外的判断代码。
 */
function saveData(state, callback) {
  if (readBroken) {
    console.log('[file-io] 上次读取解析失败，拒绝保存以免覆盖原文件')
    if (callback) callback(false)
    return
  }
  var records = (state && state.records) || {}
  // 调用方没带 sessions 时用内存里的兜底，避免把已有的 session 抹掉
  var sessions = (state && state.sessions) ? state.sessions : (cachedSessions || {})
  // 调用方没带 courses/recent 时用内存兜底，避免把课程/最近重量抹掉
  var courses = (state && state.courses) ? state.courses : (cachedCourses || [])
  var recent = (state && state.recent) ? state.recent : (cachedRecent || {})
  // 每次保存顺手裁一次（就地修改，调用方的 int_records 同步变短）
  pruneOldSessions(records, sessions)
  // 调用方没带 prs 时用内存里的兜底，避免只关心记录的保存点把 PR 表抹掉
  var prs = state && state.prs ? normalizePrs(state.prs) : (cachedPrs || {})
  cachedPrs = prs
  cachedSessions = sessions
  cachedCourses = courses
  cachedRecent = recent
  var data = {
    app: 'strength-trainer',
    version: 4,
    records: records,
    prs: prs,
    sessions: sessions,
    courses: courses,
    recent: recent
  }
  file.writeText({
    uri: STORAGE_PATH,
    text: JSON.stringify(data),
    success: function() { if (callback) callback(true) },
    fail: function() { if (callback) callback(false) }
  })
}

/** 正在进行的训练草稿（防页面重建/闪退丢数据）：整场 session + 当前计划 + 每组 */
function saveDraft(draft) {
  try {
    file.writeText({
      uri: DRAFT_PATH,
      text: JSON.stringify(draft),
      fail: function() { }
    })
  } catch (e) { }
}

function clearDraft() {
  try {
    file.writeText({ uri: DRAFT_PATH, text: '{}', fail: function() { } })
  } catch (e) { }
}

function readDraft(callback) {
  try {
    file.readText({
      uri: DRAFT_PATH,
      success: function(res) {
        var d = null
        try { d = JSON.parse(res.text) } catch (e) { d = null }
        callback(d || null)
      },
      fail: function() { callback(null) }
    })
  } catch (e) { callback(null) }
}

/** 最近操作日志（定位崩溃/闪退用，环形 40 行） */
function saveOps(text) {
  try { file.writeText({ uri: OPS_PATH, text: text, fail: function() { } }) } catch (e) { }
}

function readOps(callback) {
  try {
    file.readText({
      uri: OPS_PATH,
      success: function(res) { callback((res && res.text) || '') },
      fail: function() { callback('') }
    })
  } catch (e) { callback('') }
}

export default {
  readData: readData,
  saveData: saveData,
  saveDraft: saveDraft,
  clearDraft: clearDraft,
  readDraft: readDraft,
  saveOps: saveOps,
  readOps: readOps
}
