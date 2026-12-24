package com.hypergym

import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import com.hypergym.data.CourseSync
import com.hypergym.data.IntervalsSync
import com.hypergym.data.MiFitness
import com.hypergym.data.MiWellnessScheduler
import com.hypergym.data.MiWellnessSync
import com.hypergym.data.PrHistory
import com.hypergym.data.RecordStore
import com.hypergym.data.StatsEngine
import com.hypergym.data.TrainingDay
import com.hypergym.ui.AppCallbacks
import com.hypergym.ui.HyperGymApp
import com.hypergym.ui.UiState
import com.xiaomi.xms.wearable.Wearable
import com.xiaomi.xms.wearable.auth.AuthApi
import com.xiaomi.xms.wearable.auth.Permission
import com.xiaomi.xms.wearable.message.MessageApi
import com.xiaomi.xms.wearable.message.OnMessageReceivedListener
import com.xiaomi.xms.wearable.node.Node
import com.xiaomi.xms.wearable.node.NodeApi
import com.xiaomi.xms.wearable.service.OnServiceConnectionListener
import com.xiaomi.xms.wearable.service.ServiceApi
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * 手环联通入口：全部 xms-wearable 逻辑在此（P01-P17 调试码不变），
 * UI 状态写入 UiState，由 Compose 渲染。
 */
class MainActivity : ComponentActivity() {

    private val ui = UiState()
    private lateinit var recordStore: RecordStore
    private var lastKnownDays = -1
    private var miSyncing = false
    /** 输入 API key 时的防抖：停止输入 2.5s 后再触发补传，避免每敲一个字符就发一次请求 */
    private val icuHandler = Handler(Looper.getMainLooper())
    private val icuBackfillDebounce = Runnable { startupIntervalsSync() }

    private var nodeApi: NodeApi? = null
    private var messageApi: MessageApi? = null
    private var authApi: AuthApi? = null
    private var serviceApi: ServiceApi? = null
    private var curNode: Node? = null
    private var listenerRegistered = false

    private val messageListener = OnMessageReceivedListener { nodeId, message ->
        val text = String(message)
        runOnUiThread {
            addLog("P12 收到手环消息(${message.size}字节): " + text.take(80))
            ui.receivedLines.add(0, text)
            while (ui.receivedLines.size > 50) ui.receivedLines.removeAt(ui.receivedLines.size - 1)
            ui.status = "已连接: $nodeId | 收到 ${ui.receivedLines.size} 条"
            // Auto-reply to band ping: proves both directions
            if (text.contains("\"type\":\"ping\"")) {
                replyPing(nodeId)
            }
            // Training records: parse → dedup by date → append to shard file (30 lines/file)
            if (text.contains("training-records")) {
                recordStore.ingest(text) { r ->
                    runOnUiThread {
                        if (r.ok) {
                            addLog("S05 已落盘 date=${r.date} | ${r.reason} | 共${r.dayCount}天 ${r.fileCount}个文件(${r.totalLines}行)")
                            // 手环 v1.0.74 起会带整场时间 + 每组时间戳 + 整场心率，打一行确认收到了
                            r.date?.let { d ->
                                val day0 = recordStore.snapshotDays().firstOrNull { it.date == d }
                                val ses = day0?.sessions.orEmpty()
                                if (ses.isNotEmpty()) {
                                    val f = SimpleDateFormat("HH:mm", Locale.getDefault())
                                    val timed = day0?.records?.any { rec -> rec.sets.any { it.startMs != null } } == true
                                    val desc = if (ses.size == 1) {
                                        val se = ses[0]
                                        "整场 ${f.format(Date(se.startMs))}–${f.format(Date(se.endMs))} · 心率 ${se.hr.size} 点"
                                    } else {
                                        ses.joinToString(" / ") { f.format(Date(it.startMs)) + "–" + f.format(Date(it.endMs)) + "·" + it.hr.size + "点" }
                                    }
                                    addLog("S05b ${if (ses.size > 1) ses.size.toString() + " 场: " else ""}$desc" + (if (timed) " · 含每组时间" else ""))
                                }
                            }
                            // 落盘成功后，把手里的 PR 全量表回传给手环（手环屏0 用它显示「PR xxkg」参考值）。
                            // 只在这一个时机触发：手环每发一次训练数据 = 一次双向交换，不额外加触发器。
                            sendPrSync(nodeId)
                            // 同时把这一天推给 intervals.icu（配置了 API key 才做；后台线程，不阻塞手环链路）
                            autoSyncToIntervals(r.date)
                            // 双向同步：顺带从 intervals 拉最新「力量训练」课程 → 转换后发给手环
                            syncCoursesToBand(nodeId)
                            // 手环数据同步作为触发点：顺带把小米运动健康 → intervals Wellness 也同步一遍。
                            // （后台线程；失败只记 W 日志，不影响力量训练/课程链路；已登录才触发）
                            if (MiFitness.hasCreds(this)) syncMiWellness(3)
                        } else {
                            addLog("S06 ${r.reason}")
                        }
                        refreshDays()
                        updateStorageUi()
                    }
                }
            }
        }
    }

    private fun addLog(msg: String) {
        val ts = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        ui.logLines.add(0, "[$ts] $msg")
        while (ui.logLines.size > 200) ui.logLines.removeAt(ui.logLines.size - 1)
    }

    private fun refreshDays() {
        ui.days = recordStore.snapshotDays()
    }

    private fun updateStorageUi() {
        val count = recordStore.dayCount()
        val mode = recordStore.backendDesc()
        ui.storage = "存储: $mode | 已存 $count 天 · ${recordStore.fileCount()} 个文件"
        ui.storageSafe = !recordStore.isInternalMode()
    }

    /** 重扫数据目录（App 回前台/手动按钮触发）：文件夹里所有 .jsonl 立即并入显示，无需手环重传 */
    private fun reloadFromDisk(forceLog: Boolean) {
        recordStore.reload { days, files ->
            runOnUiThread {
                if (forceLog || days != lastKnownDays) {
                    lastKnownDays = days
                    addLog("S02r 目录重扫: $days 天 / $files 个文件")
                }
                refreshDays()
                updateStorageUi()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 测试期保持屏幕常亮，防止 HyperOS 挂起/杀掉前台 App
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        nodeApi = Wearable.getNodeApi(applicationContext)
        messageApi = Wearable.getMessageApi(applicationContext)
        authApi = Wearable.getAuthApi(applicationContext)
        serviceApi = Wearable.getServiceApi(applicationContext)
        recordStore = RecordStore.get(this)
        // intervals.icu 同步配置（API key 只存在手机本地 SharedPreferences，不进代码/日志）
        val ic = IntervalsSync.loadConfig(this)
        ui.intervalsKey = ic.apiKey
        ui.intervalsAthlete = ic.athleteId
        ui.intervalsAuto = ic.auto
        ui.intervalsBuiltin = IntervalsSync.hasBuiltinKey()
        updateIntervalsStatus()

        setContent {
            HyperGymApp(
                state = ui,
                callbacks = AppCallbacks(
                    onClear = { ui.receivedLines.clear() },
                    onReconnect = { fullFlow() },
                    onSendTest = { sendTest() },
                    onPickFolder = { pickFolder() },
                    onReload = { reloadFromDisk(forceLog = true) },
                    onDeleteDay = { date ->
                        recordStore.deleteByDate(date) { ok, days, files ->
                            runOnUiThread {
                                addLog(
                                    if (ok) "S08 已删除 $date · 剩 $days 天 / $files 个文件"
                                    else "S08 删除 $date 失败（磁盘未变更）"
                                )
                                refreshDays()
                                updateStorageUi()
                            }
                        }
                    },
                    onIntervalsConfig = { key, athlete, auto ->
                        IntervalsSync.saveConfig(this, IntervalsSync.Config(key, athlete, auto))
                        ui.intervalsKey = key
                        ui.intervalsAthlete = athlete
                        ui.intervalsAuto = auto
                        updateIntervalsStatus()
                        // 输入停下 2.5s 后，自动补传还没同步过的历史天（首次填好 key 即可生效）
                        icuHandler.removeCallbacks(icuBackfillDebounce)
                        if (key.isNotBlank() && auto) icuHandler.postDelayed(icuBackfillDebounce, 2500)
                    },
                    onIntervalsBackfill = { backfillIntervals() },
                    onMiLogin = { startActivity(Intent(this, XiaomiLoginActivity::class.java)) },
                    onMiProbe = { probeMiFitness() },
                    onMiShareProbe = { shareMiProbe() },
                    onMiSyncNow = { syncMiWellness(3) },
                    onMiBackfill = { syncMiWellness(30) },
                    onMiAutoChange = { on ->
                        MiWellnessSync.setAuto(this, on)
                        if (on) {
                            if (MiFitness.hasCreds(this)) MiWellnessScheduler.schedule(this)
                        } else {
                            MiWellnessScheduler.cancel(this)
                        }
                        refreshMiStatus()
                    },
                ),
            )
        }

        addLog("P01 SDK初始化完成")
        addLog("P02 注册服务连接监听...")
        // Check wearable service API level - decisive for protocol support
        serviceApi?.getServiceApiLevel()
            ?.addOnSuccessListener { level ->
                runOnUiThread { addLog("P02b 服务API级别=" + level) }
            }
            ?.addOnFailureListener { e ->
                runOnUiThread { addLog("P02b 服务API级别查询失败: " + e.message) }
            }
        serviceApi?.registerServiceConnectionListener(object : OnServiceConnectionListener {
            override fun onServiceConnected() {
                runOnUiThread {
                    addLog("P03 服务已连接")
                    ui.status = "服务已连接, 正在获取设备..."
                }
                fullFlow()
            }
            override fun onServiceDisconnected() {
                runOnUiThread {
                    addLog("P04 服务断开!")
                    ui.status = "服务连接断开, 点重连"
                    listenerRegistered = false
                }
            }
        })

        // 训练记录存储：SAF 目录为主（卸载重装不丢），内部存储兜底。
        // 启动即扫描目录内全部 .jsonl 分片并重建索引 → 数据页直接显示，无需手环重传。
        recordStore.init { desc, count, fileCount, warn ->
            runOnUiThread {
                addLog("S01 存储后端: $desc")
                addLog("S02 已载入 $count 天训练记录（$fileCount 个文件）")
                warn?.let { addLog("S03 警告: $it") }
                lastKnownDays = count
                refreshDays()
                updateStorageUi()
                // 启动时补传还没同步到 intervals.icu 的天（含刚配置好 key 的第一次）
                startupIntervalsSync()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP &&
                    recordStore.shouldAutoPrompt()
                ) {
                    recordStore.markPickerAsked()
                    addLog("S04 首次使用，请选择数据目录（如 Documents/HyperGym）...")
                    startActivityForResult(RecordStore.folderPickerIntent(), RecordStore.REQUEST_FOLDER)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshMiStatus()
        // 每次回到前台重扫数据目录：文件夹是数据源，外部新增/变更立即反映到展示页
        if (::recordStore.isInitialized) reloadFromDisk(forceLog = false)

        // 小米运动健康：已登录 + 自动同步开启时
        if (MiFitness.hasCreds(this) && MiWellnessSync.isAuto(this)) {
            MiWellnessScheduler.schedule(this) // 确保每晚 22:00 的定时任务在
            // 补跑：错过 22:00 的那次（今天还没成功同步过）→ 立即补一次；或刚登录后第一次
            val lastDay = MiWellnessSync.lastSyncDay(this)
            val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
            if (lastDay != MiWellnessSync.today() && (lastDay.isBlank() || hour >= 22)) {
                syncMiWellness(3)
            }
        }
    }

    // ---------------- 小米运动健康（同步） ----------------

    private fun refreshMiStatus() {
        ui.miLogin = MiFitness.hasCreds(this)
        ui.miAuto = MiWellnessSync.isAuto(this)
        ui.miSyncInfo = MiWellnessSync.lastResultText(this)
        if (ui.miLogin) {
            if (ui.miStatus.startsWith("未登录") || ui.miStatus.isBlank() || ui.miStatus.startsWith("已登录")) {
                val c = MiFitness.loadCreds(this)
                ui.miStatus = "已登录（userId 尾号 ${c.userId.takeLast(4)}）"
            }
        } else {
            ui.miStatus = "未登录小米账号"
        }
    }

    /** 同步最近 [days] 天：小米云端 → intervals.icu Wellness（后台线程） */
    private fun syncMiWellness(days: Int) {
        if (!MiFitness.hasCreds(this)) {
            addLog("W20 未登录小米账号，先点「登录小米账号」")
            return
        }
        if (miSyncing) {
            addLog("W20 小米同步正在进行中…")
            return
        }
        miSyncing = true
        ui.miSyncInfo = "正在同步最近 $days 天…"
        addLog("W30 开始同步小米运动健康（最近 $days 天）→ intervals.icu")
        Thread {
            try {
                val r = MiWellnessSync.sync(this, days) { s -> runOnUiThread { addLog("W31 $s") } }
                runOnUiThread {
                    addLog((if (r.ok) "W32 " else "W34 ") + r.message)
                    miSyncing = false
                    refreshMiStatus()
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    addLog("W34 同步失败: " + (t.message ?: t.javaClass.simpleName))
                    miSyncing = false
                    refreshMiStatus()
                }
            }
        }.start()
    }

    /** 拉最近 3 天云端原始数据做探测（后台线程） */
    private fun probeMiFitness() {
        if (!MiFitness.hasCreds(this)) {
            addLog("W20 未登录小米账号，先点「登录小米账号」")
            return
        }
        ui.miStatus = "正在探测云端数据…"
        addLog("W20 开始探测小米运动健康云端数据（最近 3 天）…")
        Thread {
            try {
                val summary = MiFitness.probe(this, 3)
                runOnUiThread {
                    for (line in summary.split("\n")) addLog("W21 $line")
                    ui.miStatus = "探测完成，结果已写入日志（可点「分享探测结果」）"
                    addLog("W22 探测完成（原始 JSON 已保存到 Android/data/com.hypergym/files/xiaomi_probe.json）")
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    addLog("W29 探测失败: " + (t.message ?: t.javaClass.simpleName))
                    ui.miStatus = "探测失败: " + (t.message ?: t.javaClass.simpleName)
                }
            }
        }.start()
    }

    private fun shareMiProbe() {
        val text = MiFitness.lastProbeSummary(this)
        if (text.isBlank()) {
            addLog("W20 还没有探测结果，先点「抓取云端数据」")
            return
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "HyperGym 小米运动健康探测结果")
            putExtra(Intent.EXTRA_TEXT, text)
        }
        startActivity(Intent.createChooser(intent, "分享探测结果"))
    }

    private fun pickFolder() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            addLog("S04 手动打开数据目录选择...")
            startActivityForResult(RecordStore.folderPickerIntent(), RecordStore.REQUEST_FOLDER)
        } else {
            addLog("S04 系统版本过低，不支持SAF目录（仅内部存储）")
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, result: Intent?) {
        super.onActivityResult(requestCode, resultCode, result)
        if (requestCode == RecordStore.REQUEST_FOLDER) {
            recordStore.markPickerAsked()
            val uri = if (resultCode == RESULT_OK) result?.data else null
            recordStore.onFolderPicked(uri) { msg ->
                runOnUiThread {
                    addLog("S07 $msg")
                    refreshDays()
                    updateStorageUi()
                }
            }
        }
    }

    // Full flow: permissions → device → sdk permission → listener
    private fun fullFlow() {
        if (curNode == null || !listenerRegistered) {
            requestAndroidPermissions()
        } else {
            addLog("P10 监听已在运行(nodeId=${curNode?.id})")
            ui.status = "已连接: ${curNode?.id} | 等待接收数据..."
        }
    }

    private val PERMISSION_REQUEST_CODE = 1001

    private fun requestAndroidPermissions() {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            if (checkSelfPermission("android.permission.ACCESS_FINE_LOCATION") != PackageManager.PERMISSION_GRANTED) {
                needed.add("android.permission.ACCESS_FINE_LOCATION")
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (checkSelfPermission("android.permission.BLUETOOTH_CONNECT") != PackageManager.PERMISSION_GRANTED) {
                needed.add("android.permission.BLUETOOTH_CONNECT")
            }
            if (checkSelfPermission("android.permission.BLUETOOTH_SCAN") != PackageManager.PERMISSION_GRANTED) {
                needed.add("android.permission.BLUETOOTH_SCAN")
            }
        }
        if (needed.isNotEmpty()) {
            addLog("P05 请求Android权限: ${needed.size}项")
            requestPermissions(needed.toTypedArray(), PERMISSION_REQUEST_CODE)
        } else {
            addLog("P05 Android权限OK")
            getConnectedDevice()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val granted = grantResults.count { it == PackageManager.PERMISSION_GRANTED }
        addLog("P05 权限结果 $granted/${permissions.size} 通过")
        getConnectedDevice()
    }

    private fun getConnectedDevice() {
        addLog("P06 查询已连接设备...")
        nodeApi?.connectedNodes?.addOnSuccessListener { nodes ->
            if (nodes.isNotEmpty()) {
                curNode = nodes[0]
                val nodeId = nodes[0].id
                addLog("P06 找到设备: $nodeId")
                ui.status = "设备: $nodeId | 申请SDK权限..."
                // Decisive check: does the wearable service know our band app?
                nodeApi?.isWearAppInstalled(nodeId)
                    ?.addOnSuccessListener { installed ->
                        runOnUiThread {
                            addLog(if (installed) "P17 手环端应用已注册: true"
                                   else "P17 手环端应用已注册: FALSE! 服务不认识手环App")
                        }
                    }
                    ?.addOnFailureListener { e ->
                        runOnUiThread { addLog("P17 查询手环应用失败: " + e.message) }
                    }
                requestSdkPermission()
            } else {
                addLog("P07 未找到设备! 请确认手环已连接运动健康")
                ui.status = "P07 未找到设备"
            }
        }?.addOnFailureListener {
            addLog("P07 查询设备失败: ${it.message}")
            ui.status = "获取设备失败: ${it.message}"
        }
    }

    private fun requestSdkPermission() {
        val node = curNode ?: return
        addLog("P08 申请SDK权限(DEVICE_MANAGER+NOTIFY)...")
        authApi?.requestPermission(node.id, Permission.DEVICE_MANAGER, Permission.NOTIFY)
            ?.addOnSuccessListener { permissions ->
                val granted = permissions.joinToString { it.name }
                addLog("P08 SDK权限授予: $granted")
                registerListener()
            }?.addOnFailureListener {
                addLog("P09 SDK权限失败: ${it.message}")
                registerListener()
            }
    }

    private fun registerListener() {
        val node = curNode ?: return
        addLog("P10 注册消息监听(nodeId=${node.id})...")
        messageApi?.addListener(node.id, messageListener)
            ?.addOnSuccessListener {
                listenerRegistered = true
                addLog("P10 监听注册成功, 等待手环数据...")
                ui.status = "已连接: ${node.id} | 等待接收数据..."
            }?.addOnFailureListener {
                addLog("P11 监听注册失败: ${it.message}")
                ui.status = "注册监听失败: ${it.message}"
            }
    }

    // Auto-reply to band ping
    private fun replyPing(nodeId: String) {
        val reply = "{\"type\":\"ping-reply\",\"t\":${System.currentTimeMillis()},\"src\":\"phone\"}"
        messageApi?.sendMessage(nodeId, reply.toByteArray())
            ?.addOnSuccessListener { addLog("P13 已回包给手环") }
            ?.addOnFailureListener { addLog("P14 回包失败: ${it.message}") }
    }

    /**
     * 把手环需要的 PR 全量表下发给它（手环屏0 显示「PR xxkg」参考值）。
     *
     * 手机**不维护**「已下发过什么」的镜像 —— PR 每次都从全部历史现算（[StatsEngine.bestWeights]），
     * 所以这里每次都是**全量**下发。好处：不需要 diff、不需要版本令牌，手环重装或两边不一致
     * 都会在下一次下发时被整体覆盖修正。整表约 28 项、几百字节，比一条训练记录还小。
     *
     * 手环侧对应 `index.ux` 的 `_applyPrSync()`（收到后整体替换并落盘）。
     *
     * 注意：只有「带配重」的动作才有 PR（`weight > 0`），所以表里通常不足 28 项；
     * 手环上没出现的动作就不显示那一行。
     */
    private fun sendPrSync(nodeId: String) {
        // 手机端只留最近 10 次后，PR 靠 PrHistory 这张「历史最高」表兜住（详见 PrHistory 的注释）
        val prs = PrHistory.merged(this, recordStore.snapshotDays())
        if (prs.isEmpty()) {
            addLog("P18 暂无 PR 可下发（还没有带配重的记录）")
            return
        }
        val prsObj = JSONObject()
        for ((name, weight) in prs) prsObj.put(name, weight)
        val msg = JSONObject()
            .put("type", "pr-sync")
            .put("prs", prsObj)
            .toString()
        messageApi?.sendMessage(nodeId, msg.toByteArray())
            ?.addOnSuccessListener { addLog("P18 已下发 PR 表（${prs.size} 项）") }
            ?.addOnFailureListener { addLog("P19 PR 表下发失败: ${it.message}") }
    }

    // ---------------- 课程同步（intervals.icu → 手环） ----------------

    /**
     * 手环数据落盘成功后：从 intervals.icu「力量训练」文件夹拉最新课程 → 解析、转换 →
     * 连同「动作 → 最近最常做的重量」一起发给手环（course-sync）。
     * 任何失败只记日志、不影响训练数据上传和 intervals 同步（手环保留原来的课程）。
     */
    private fun syncCoursesToBand(nodeId: String) {
        Thread {
            try {
                val courses = CourseSync.fetchCourses(this)
                val recent = CourseSync.buildRecentWeights(recordStore.snapshotDays())
                val msg = CourseSync.buildMessage(courses, recent)
                runOnUiThread {
                    addLog("C01 已从 intervals 读取课程 ${courses.size} 门，正在发给手环…")
                    messageApi?.sendMessage(nodeId, msg.toByteArray())
                        ?.addOnSuccessListener { addLog("C01 课程已发给手环（${courses.size} 门 + 最近重量 ${recent.size} 项）") }
                        ?.addOnFailureListener { e -> addLog("C02 课程发给手环失败: ${e.message}") }
                }
            } catch (t: Throwable) {
                runOnUiThread { addLog("C02 课程同步失败（保留手环原课程）: " + (t.message ?: t.javaClass.simpleName)) }
            }
        }.start()
    }

    // ---------------- intervals.icu 同步 ----------------

    /** 手机端只留最近这么多次训练（其余已同步到 intervals.icu 的会被裁掉） */
    private val KEEP_RECENT_DAYS = 10

    private fun updateIntervalsStatus(lastResult: String? = null) {
        val cfg = IntervalsSync.loadConfig(this)
        ui.intervalsStatus = when {
            lastResult != null -> lastResult
            cfg.apiKey.isBlank() -> "未配置 API key（填好即生效）"
            !cfg.auto -> "自动同步关（可点「补传全部历史」）"
            ui.intervalsBuiltin -> "API key 已内置 · 自动同步开 · 已同步 ${IntervalsSync.syncedDates(this).size} 天"
            else -> "已配置 · 自动同步开 · 已同步 ${IntervalsSync.syncedDates(this).size} 天"
        }
    }

    /**
     * 手机端只保留最近 [KEEP_RECENT_DAYS] 次训练：
     * 先把当前全部记录的最高重量归并进 PrHistory（PR 不随裁剪变低），
     * 再删掉超出窗口、且**已经在 intervals.icu 同步成功**的旧日期（没同步过的不删）。
     */
    private fun prunePhoneToRecent() {
        PrHistory.mergeAll(this, recordStore.snapshotDays())
        val synced = IntervalsSync.syncedDates(this)
        recordStore.pruneToRecent(KEEP_RECENT_DAYS, synced) { removed, _, _ ->
            runOnUiThread {
                if (removed.isNotEmpty()) {
                    addLog("I05 已裁剪手机端旧记录 ${removed.size} 天（只留最近 $KEEP_RECENT_DAYS 次；这些天都已在 intervals.icu）")
                    refreshDays()
                    updateStorageUi()
                }
            }
        }
    }

    /** 启动时补传「还没同步过」的天（比如刚填好 API key 的第一次），只同步漏掉的那些 */
    private fun startupIntervalsSync() {
        val cfg = IntervalsSync.loadConfig(this)
        if (cfg.apiKey.isBlank() || !cfg.auto) return
        val synced = IntervalsSync.syncedDates(this)
        val missing = recordStore.snapshotDays().filter { it.date !in synced }.sortedBy { it.date }
        if (missing.isEmpty()) {
            prunePhoneToRecent()
            return
        }
        Thread {
            var okCount = 0
            for (d in missing) {
                val res = IntervalsSync.syncDay(d, cfg.apiKey, cfg.athleteId)
                if (res.ok) {
                    okCount++
                    IntervalsSync.markSynced(this, d.date)
                }
                runOnUiThread {
                    addLog(if (res.ok) "I01 已同步 ${d.date} → intervals.icu" else "I02 同步 ${d.date} 失败：${res.message}")
                }
            }
            runOnUiThread {
                addLog("I04 补传完成：$okCount / ${missing.size} 天")
                updateIntervalsStatus("补传完成 $okCount / ${missing.size} 天")
                prunePhoneToRecent()
            }
        }.start()
    }

    /** 手环数据落盘成功后自动调用：把这一天推给 intervals.icu（后台线程） */
    private fun autoSyncToIntervals(date: String?) {
        if (date == null) return
        val cfg = IntervalsSync.loadConfig(this)
        if (cfg.apiKey.isBlank()) {
            addLog("I03 未配置 intervals.icu API key，跳过同步")
            return
        }
        if (!cfg.auto) return
        val day = recordStore.snapshotDays().firstOrNull { it.date == date } ?: return
        Thread {
            val res = IntervalsSync.syncDay(day, cfg.apiKey, cfg.athleteId)
            runOnUiThread {
                if (res.ok) {
                    IntervalsSync.markSynced(this, date)
                    addLog("I01 已同步 $date → intervals.icu（${day.records.size} 条记录，${res.message}）")
                    updateIntervalsStatus("最近同步 $date 成功")
                    prunePhoneToRecent()
                } else {
                    addLog("I02 同步 $date 失败：${res.message}")
                    updateIntervalsStatus("最近同步 $date 失败：${res.message}")
                }
            }
        }.start()
    }

    /** 把手机里的全部历史天逐天推给 intervals.icu（已存在的那天会被更新，不会重复新建） */
    private fun backfillIntervals() {
        val cfg = IntervalsSync.loadConfig(this)
        if (cfg.apiKey.isBlank()) {
            addLog("I03 未配置 intervals.icu API key，无法补传")
            ui.intervalsStatus = "未配置 API key（填好即生效）"
            return
        }
        val days = recordStore.snapshotDays().sortedBy { it.date }
        if (days.isEmpty()) {
            addLog("I03 没有可补传的训练记录")
            return
        }
        ui.intervalsStatus = "正在补传 0 / ${days.size} …"
        Thread {
            var okCount = 0
            for (d in days) {
                val res = IntervalsSync.syncDay(d, cfg.apiKey, cfg.athleteId)
                if (res.ok) {
                    okCount++
                    IntervalsSync.markSynced(this, d.date)
                    runOnUiThread { addLog("I01 已同步 ${d.date} → intervals.icu") }
                } else {
                    runOnUiThread { addLog("I02 同步 ${d.date} 失败：${res.message}") }
                }
                runOnUiThread { ui.intervalsStatus = "正在补传 $okCount / ${days.size} …" }
            }
            runOnUiThread {
                addLog("I04 补传完成：$okCount / ${days.size} 天")
                updateIntervalsStatus("补传完成 $okCount / ${days.size} 天")
                prunePhoneToRecent()
            }
        }.start()
    }

    // Manual test: phone → band direction
    private fun sendTest() {
        val node = curNode ?: run {
            addLog("P15 无设备, 无法测试发送")
            ui.status = "无设备"
            return
        }
        val msg = "{\"type\":\"ping-reply\",\"t\":${System.currentTimeMillis()},\"src\":\"phone-manual\"}"
        messageApi?.sendMessage(node.id, msg.toByteArray())
            ?.addOnSuccessListener { addLog("P15 测试发送成功(看手环B09/B10)") }
            ?.addOnFailureListener { addLog("P16 测试发送失败: ${it.message}") }
    }
}
