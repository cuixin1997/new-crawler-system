package com.crawler.executor

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 设备概览 / 运行日志 / 执行配置。界面不参与服务与任务的生命周期。 */
class MainActivity : ComponentActivity() {
    private val notifPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.BLACK),
            navigationBarStyle = SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.BLACK),
        )
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        setContent { ExecutorTheme { ExecutorApp() } }
        ExecutorStartup.onAppOpened(applicationContext)
    }
}

@Composable
fun ExecutorApp() {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val state by ExecutorState.ui.collectAsState()
    val context = LocalContext.current
    val labels = listOf("设备概览", "运行日志", "执行配置")
    Scaffold(
        modifier = Modifier.fillMaxSize().imePadding(),
        containerColor = ConsoleColors.Background,
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            Row(
                Modifier.fillMaxWidth()
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                    .padding(horizontal = 20.dp, vertical = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(11.dp),
            ) {
                Box(Modifier.size(41.dp).clip(RoundedCornerShape(13.dp)).background(ConsoleColors.Primary), contentAlignment = Alignment.Center) {
                    ConsoleIcon(IconKind.Dashboard, Color.White, Modifier.size(22.dp))
                }
                Column(Modifier.weight(1f)) {
                    Text("爬虫执行器", style = MaterialTheme.typography.titleLarge)
                    Text("${labels[tab]} · DEVICE CONSOLE", style = MaterialTheme.typography.labelSmall, color = ConsoleColors.Muted)
                }
                StatusPill(
                    when {
                        state.running && state.currentTask.isNotEmpty() -> "执行中"
                        state.connected && state.preparing -> "在线 · 准备中"
                        state.connected -> "在线"
                        state.running -> "连接中"
                        state.preparing -> "准备中"
                        else -> "已停止"
                    },
                    when {
                        state.connected -> ConsoleColors.Success
                        state.running || state.preparing -> ConsoleColors.Warning
                        else -> ConsoleColors.Muted
                    },
                )
            }
        },
        bottomBar = {
            Surface(color = Color.White) {
                Column {
                    HorizontalDivider(color = ConsoleColors.Line)
                    NavigationBar(
                        containerColor = Color.White, tonalElevation = 0.dp,
                        windowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal),
                    ) {
                        labels.forEachIndexed { index, label ->
                            NavigationBarItem(
                                selected = tab == index, onClick = { tab = index },
                                icon = { ConsoleIcon(listOf(IconKind.Dashboard, IconKind.Logs, IconKind.Settings)[index], if (tab == index) ConsoleColors.Primary else ConsoleColors.Muted, Modifier.size(22.dp)) },
                                label = { Text(label, style = MaterialTheme.typography.labelMedium) },
                                colors = NavigationBarItemDefaults.colors(
                                    selectedIconColor = ConsoleColors.Primary, selectedTextColor = ConsoleColors.Primary,
                                    unselectedTextColor = ConsoleColors.Muted, indicatorColor = ConsoleColors.PrimarySoft,
                                ),
                            )
                        }
                    }
                }
            }
        },
    ) { padding ->
        when (tab) {
            0 -> StatusTab(state, padding,
                onStart = {
                    val cfg = Config.load(context.getSharedPreferences("config", Context.MODE_PRIVATE))
                    ExecutorStartup.requestStart(context, prepareAccessibility = cfg.autoRootAccessibility)
                },
                onStop = { ExecutorStartup.stop(context) },
            )
            1 -> LogTab(state, padding)
            else -> ConfigTab(padding)
        }
    }
}

@Composable
fun StatusTab(state: ExecutorState.Ui, padding: PaddingValues, onStart: () -> Unit, onStop: () -> Unit) {
    val context = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) { while (true) { delay(1000); tick++ } }
    val buffered = remember(tick) { HookReceiver.bufferedCount() }
    Column(
        Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)
            .verticalScroll(rememberScrollState()).padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
            .background(Color.White).border(1.dp, ConsoleColors.Line, RoundedCornerShape(16.dp)).padding(21.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box(Modifier.size(7.dp).background(if (state.connected) ConsoleColors.Success else ConsoleColors.Muted, CircleShape))
                    Text("EXECUTOR / 运行中心", color = ConsoleColors.Primary, style = MaterialTheme.typography.labelMedium)
                }
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(when {
                        state.running && state.currentTask.isNotEmpty() -> "任务正在执行"
                        state.connected -> "设备已在线"
                        state.running -> "正在连接平台"
                        state.preparing -> "正在准备运行"
                        else -> "准备好，随时启动"
                    }, style = MaterialTheme.typography.headlineMedium, color = ConsoleColors.Ink)
                    Text(state.connectionStatus, color = ConsoleColors.Muted, style = MaterialTheme.typography.bodyMedium)
                    Text(state.status, color = ConsoleColors.Muted, style = MaterialTheme.typography.bodyMedium)
                }
                if (state.currentTask.isNotEmpty()) {
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(ConsoleColors.PrimarySoft).padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        ConsoleIcon(IconKind.Task, ConsoleColors.Primary, Modifier.size(19.dp))
                        Column(Modifier.weight(1f)) {
                            Text("当前任务", style = MaterialTheme.typography.labelSmall, color = ConsoleColors.Primary)
                            Text(state.currentTask, style = MaterialTheme.typography.bodyMedium, color = ConsoleColors.Ink)
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(onClick = onStart, enabled = !state.running && !state.preparing,
                        modifier = Modifier.weight(1f).heightIn(min = 47.dp), shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = ConsoleColors.Primary, contentColor = Color.White,
                            disabledContainerColor = ConsoleColors.Background, disabledContentColor = ConsoleColors.Muted,
                        )) {
                        if (state.preparing) {
                            CircularProgressIndicator(Modifier.size(16.dp), color = ConsoleColors.Muted, strokeWidth = 2.dp)
                            Spacer(Modifier.width(8.dp))
                        }
                        Text(if (state.preparing) "正在准备…" else if (state.running) "已启动" else "启动执行器")
                    }
                    OutlinedButton(onClick = onStop, enabled = state.running || state.preparing,
                        modifier = Modifier.heightIn(min = 47.dp), shape = RoundedCornerShape(10.dp),
                        border = androidx.compose.foundation.BorderStroke(1.dp, ConsoleColors.Line),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = ConsoleColors.Ink, disabledContentColor = ConsoleColors.Muted.copy(alpha = .6f))) { Text("停止") }
                }
            }
        }
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Color.White).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("远程页面调试", style = MaterialTheme.typography.titleMedium)
            Text(remember(tick) { DeviceControlService.connectionStatus }, style = MaterialTheme.typography.bodySmall, color = ConsoleColors.Muted)
            Text("可在停止自动采集后单独开启，供 MCP 查看截图、UI 树和受控操作。", style = MaterialTheme.typography.bodySmall, color = ConsoleColors.Muted)
            OutlinedButton(onClick = {
                if (DeviceControlService.running) DeviceControlService.stop(context) else DeviceControlService.start(context)
            }) { Text(if (remember(tick) { DeviceControlService.running }) "关闭远程调试" else "开启远程调试") }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            MetricCard("成功任务", state.taskOk.toString(), ConsoleColors.Success, IconKind.Check, Modifier.weight(1f))
            MetricCard("失败任务", state.taskFail.toString(), ConsoleColors.Error, IconKind.Alert, Modifier.weight(1f))
            MetricCard("镜像缓冲", buffered.toString(), ConsoleColors.Primary, IconKind.Layers, Modifier.weight(1f))
        }
        TargetAccountCards(state.currentTask.isNotEmpty())
        CapabilityCard(state)
        Text("打开 APP 后自动登录在线；云端绑定业务且执行能力就绪后，自动领取到期任务。", style = MaterialTheme.typography.bodySmall, color = ConsoleColors.Muted, modifier = Modifier.padding(horizontal = 3.dp))
        Spacer(Modifier.height(6.dp))
    }
}

@Composable
private fun TargetAccountCards(taskRunning: Boolean) {
    var entries by remember { mutableStateOf(emptyList<org.json.JSONObject>()) }
    LaunchedEffect(Unit) {
        while (true) {
            entries = withContext(Dispatchers.IO) {
                runCatching { RequestLimiter.snapshot().let { rows -> (0 until rows.length()).map(rows::getJSONObject) } }
                    .getOrDefault(emptyList())
            }
            delay(1000)
        }
    }
    SectionHeading("目标账号与请求额度", "本机持久保存")
    if (entries.isEmpty()) {
        ConsoleCard { Text("读取后台业务策略后显示目标 APP。额度默认关闭；不会自动切换目标账号。", style = MaterialTheme.typography.bodySmall, color = ConsoleColors.Muted) }
    }
    for (entry in entries) {
        val app = entry.optString("app")
        val selected = entry.optString("account")
        var account by remember(app, selected) { mutableStateOf(selected) }
        var message by remember(app) { mutableStateOf("") }
        var saving by remember(app) { mutableStateOf(false) }
        val scope = rememberCoroutineScope()
        val reason = entry.optString("reason")
        ConsoleCard {
            Text(app, style = MaterialTheme.typography.titleSmall)
            Text(when (reason) {
                "ACCOUNT_REQUIRED" -> "待选择真实目标账号"
                "ACCOUNT_DETECTING" -> "正在读取小红书本地账号"
                "ACCOUNT_UNAVAILABLE" -> "账号读取失败或正在切换，自动任务已暂缓"
                "ACCOUNT_LOGGED_OUT" -> "小红书本地标记为未登录，请先登录"
                "ACCOUNT_CHANGED" -> "账号已变化，等待新账号计数同步"
                "DAILY_LIMIT" -> "今日额度已用完，请人工换号"
                "COOLDOWN" -> "冷却中 · 剩余 ${((entry.optLong("cooldownUntil") - System.currentTimeMillis()) / 1000).coerceAtLeast(0)} 秒"
                "COUNTER_NOT_READY" -> if (entry.optBoolean("uncertain")) "当日计量有丢失，请人工换号或等待次日" else "请手动打开目标 APP，等待 HOOK 计数同步"
                else -> if (entry.optBoolean("enabled")) "可继续自动化" else "请求额度未启用"
            }, color = if (reason.isEmpty()) ConsoleColors.Success else ConsoleColors.Warning,
                style = MaterialTheme.typography.bodyMedium)
            val maximum = entry.optLong("dailyLimit")
            Text("${entry.optString("day")} · 今日 ${entry.optLong("used")} / ${if (maximum > 0) maximum.toString() else "不限"} · ${entry.optString("timezone")}",
                style = MaterialTheme.typography.bodySmall, color = ConsoleColors.Muted)
            Text("每 ${entry.optLong("requestLimit")} 次 / 休息 ${entry.optLong("restSeconds")} 秒 · 待同步 ${entry.optLong("pending")} 条",
                style = MaterialTheme.typography.bodySmall, color = ConsoleColors.Muted)
            if (entry.optBoolean("autoAccount")) {
                val identityReady = entry.optString("identityState") == "READY" &&
                    reason !in setOf("ACCOUNT_DETECTING", "ACCOUNT_UNAVAILABLE", "ACCOUNT_LOGGED_OUT")
                val nickname = entry.optString("nickname")
                if (nickname.isNotBlank()) Text(if (identityReady) nickname else "上次识别：$nickname", style = MaterialTheme.typography.titleMedium)
                val redId = entry.optString("redId")
                if (redId.isNotBlank()) Text("小红书号：$redId", style = MaterialTheme.typography.bodySmall, color = ConsoleColors.Muted)
                OutlinedTextField(selected, {}, readOnly = true, label = { Text(if (identityReady) "本地自动识别的用户 ID" else "上次识别的用户 ID") },
                    singleLine = true, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp))
                OutlinedButton(enabled = !saving, onClick = {
                    saving = true
                    scope.launch {
                        withContext(Dispatchers.IO) { TargetAccountDetector.refreshNow() }
                        message = "已重新检查本地账号，识别结果以上方状态为准。"
                        saving = false
                    }
                }, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp)) { Text("重新识别账号") }
                Text("自动识别当前本地登录资料，无需手填。换号后保留各账号原有计数；资料不一致时暂缓自动任务。",
                    style = MaterialTheme.typography.bodySmall, color = ConsoleColors.Muted)
            } else {
                OutlinedTextField(account, { account = it }, label = { Text("目标 APP 账号 ID") },
                    placeholder = { Text("填写当前已手动登录的目标账号标识") }, singleLine = true,
                    enabled = !taskRunning && !saving, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp))
                OutlinedButton(enabled = !taskRunning && !saving && account.isNotBlank(), onClick = {
                    saving = true
                    scope.launch {
                        val result = withContext(Dispatchers.IO) { runCatching { RequestLimiter.selectAccount(app, account) } }
                        message = result.fold({ "已记录账号，等待计数通道同步；不会替你登录或切号。" }, { it.message.orEmpty() })
                        saving = false
                    }
                }, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp)) {
                    Text(if (taskRunning) "请先停止当前任务再确认账号" else "确认当前手动登录的账号")
                }
            }
            if (message.isNotEmpty()) Text(message, style = MaterialTheme.typography.bodySmall, color = ConsoleColors.Muted)
            Text("仅统计已接入的 OkHttp 网络请求，独立于正文 URL 筛选。换业务、重启或切回旧账号不会清零；不拦截用户手动流量。",
                style = MaterialTheme.typography.bodySmall, color = ConsoleColors.Muted)
        }
    }
}

@Composable
private fun MetricCard(label: String, value: String, color: Color, icon: IconKind, modifier: Modifier) {
    Card(modifier, colors = CardDefaults.cardColors(containerColor = Color.White),
        border = androidx.compose.foundation.BorderStroke(1.dp, ConsoleColors.Line)) {
        Column(Modifier.padding(13.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            ConsoleIcon(icon, color, Modifier.size(19.dp))
            Text(value, style = MaterialTheme.typography.headlineMedium)
            Text(label, style = MaterialTheme.typography.labelMedium, color = ConsoleColors.Muted)
        }
    }
}

@Composable
fun CapabilityCard(state: ExecutorState.Ui) {
    val context = LocalContext.current
    var refresh by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) { while (true) { delay(1000); refresh++ } }
    val (a11y, a11yReason) = remember(refresh) { AccessibilityBridge.ready(context) }
    val hook = remember(refresh) { HookReceiver.started }
    val recentHook = remember(refresh) { HookReceiver.lastApp }
    val overlayAllowed = remember(refresh) { Settings.canDrawOverlays(context) }
    val hookSummary = remember(refresh) { HookRegistry.summary() }
    SectionHeading("能力服务", "连接与权限")
    ConsoleCard {
        CapabilityHeader(IconKind.Accessibility, "无障碍自动化", if (a11y) "已连接" else "未就绪", a11y)
        Text(if (a11y) "已连接，可执行页面点击、滚动与内容读取。" else a11yReason, style = MaterialTheme.typography.bodySmall, color = ConsoleColors.Muted)
        if (!a11y) {
            OutlinedButton(enabled = !state.preparing, onClick = { ExecutorStartup.enableRootOnly(context) },
                modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp)) {
                Text(if (state.preparing) "正在等待 ROOT 授权与连接…" else "ROOT 开启无障碍")
            }
        }
        if (state.preparing) Text("首次使用请在 ROOT 弹窗中授权，连接最多等待 30 秒。", style = MaterialTheme.typography.bodySmall, color = ConsoleColors.Warning)
        state.rootResult?.let { result ->
            Text(result.message, style = MaterialTheme.typography.bodySmall, color = if (result.connected) ConsoleColors.Success else ConsoleColors.Warning)
        }
        TextButton(onClick = { openSettings(context, Settings.ACTION_ACCESSIBILITY_SETTINGS) }, contentPadding = PaddingValues(0.dp)) {
            Text("打开系统无障碍设置", style = MaterialTheme.typography.labelMedium)
        }
        HorizontalDivider(color = ConsoleColors.Line)
        CapabilityHeader(IconKind.Layers, "HOOK 流量通道", if (hook) "监听中" else "未运行", hook)
        Text(when {
            !hook -> "启动执行器后开启接收通道。"
            recentHook.isNotEmpty() -> "最近流量来源：$recentHook"
            else -> "接收通道已监听，尚未收到目标 App 流量。"
        }, style = MaterialTheme.typography.bodySmall, color = ConsoleColors.Muted)
        Text(hookSummary, style = MaterialTheme.typography.bodySmall, color = ConsoleColors.Muted)
    }
    ConsoleCard {
        CapabilityHeader(IconKind.Window, "全局悬浮窗", if (overlayAllowed) "已授权" else "待授权", overlayAllowed)
        Text("在其他 App 上方查看运行状态，快速打开或停止执行器。", style = MaterialTheme.typography.bodySmall, color = ConsoleColors.Muted)
        if (!overlayAllowed) {
            OutlinedButton(onClick = { openSettings(context, Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}")) },
                modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp)) { Text("授权悬浮窗") }
        }
        HorizontalDivider(color = ConsoleColors.Line)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            IconTile(IconKind.Shield)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("进程守护", style = MaterialTheme.typography.titleSmall)
                Text(state.watchdogStatus, style = MaterialTheme.typography.bodySmall, color = ConsoleColors.Muted)
            }
        }
        Text("ROOT 守护约 2 秒检查进程，手动停止执行器会同时关闭守护。", style = MaterialTheme.typography.bodySmall, color = ConsoleColors.Muted)
    }
}

@Composable
private fun CapabilityHeader(icon: IconKind, title: String, status: String, ready: Boolean) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        IconTile(icon)
        Text(title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
        StatusPill(status, if (ready) ConsoleColors.Success else ConsoleColors.Warning)
    }
}

@Composable
fun LogTab(state: ExecutorState.Ui, padding: PaddingValues) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var exporting by remember { mutableStateOf(false) }
    val exportLogs = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) scope.launch {
            exporting = true
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(uri)?.use { ExecutorFileLog.exportTo(it) }
                        ?: error("无法写入选择的文件")
                }
            }
            exporting = false
            result.onSuccess { count ->
                Toast.makeText(context, "已导出 $count 个日志文件", Toast.LENGTH_LONG).show()
            }.onFailure { failure ->
                ExecutorState.error("日志导出失败", failure)
                Toast.makeText(context, "日志导出失败，请检查保存位置和存储空间", Toast.LENGTH_LONG).show()
            }
        }
    }
    var query by rememberSaveable { mutableStateOf("") }
    var errorsOnly by rememberSaveable { mutableStateOf(false) }
    val visible = remember(state.logs, query, errorsOnly) {
        state.logs.asReversed().filter { it.contains(query.trim(), ignoreCase = true) && (!errorsOnly || isProblemLog(it)) }
    }
    LazyColumn(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding),
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            SectionHeading("运行日志", "最新在前 · ${state.logs.size} 条")
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(onClick = { exportLogs.launch("executor-logs.zip") }, enabled = !exporting) {
                    Text(if (exporting) "正在导出…" else "导出7天日志")
                }
                TextButton(onClick = { ExecutorState.clearLogs() }, enabled = state.logs.isNotEmpty()) { Text("清空显示") }
            }
            Text("文件日志按天保存，保留最近7天；清空显示后仍可导出。", style = MaterialTheme.typography.bodySmall, color = ConsoleColors.Muted)
            ExecutorFileLog.lastError?.let {
                Text("文件日志写入异常，请检查存储空间。", style = MaterialTheme.typography.bodySmall, color = ConsoleColors.Error)
            }
            Spacer(Modifier.height(14.dp))
            OutlinedTextField(value = query, onValueChange = { query = it },
                placeholder = { Text("搜索任务、模块或关键词", style = MaterialTheme.typography.bodyMedium) },
                leadingIcon = { ConsoleIcon(IconKind.Search, ConsoleColors.Muted, Modifier.size(20.dp)) },
                trailingIcon = if (query.isNotEmpty()) { { TextButton(onClick = { query = "" }) { Text("清除") } } } else null,
                modifier = Modifier.fillMaxWidth(), singleLine = true, shape = RoundedCornerShape(15.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                FilterChip(selected = !errorsOnly, onClick = { errorsOnly = false }, label = { Text("全部日志") }, modifier = Modifier.weight(1f))
                FilterChip(selected = errorsOnly, onClick = { errorsOnly = true }, label = { Text("异常 / 警告") }, modifier = Modifier.weight(1f))
            }
            Text("当前显示 ${visible.size} 条", style = MaterialTheme.typography.labelSmall, color = ConsoleColors.Muted)
        }
        if (visible.isEmpty()) item {
            ConsoleCard {
                Column(Modifier.fillMaxWidth().padding(vertical = 30.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(9.dp)) {
                    Box(Modifier.size(56.dp).background(ConsoleColors.Background, CircleShape), contentAlignment = Alignment.Center) {
                        ConsoleIcon(IconKind.Logs, ConsoleColors.Muted, Modifier.size(25.dp))
                    }
                    Text(if (state.logs.isEmpty()) "等待第一条运行记录" else "没有找到匹配日志", style = MaterialTheme.typography.titleMedium)
                    Text(if (state.logs.isEmpty()) "启动执行器后，运行过程会显示在这里。" else "试试其他关键词，或切换至全部日志。", style = MaterialTheme.typography.bodySmall, color = ConsoleColors.Muted)
                }
            }
        }
        items(visible) { line ->
            val problem = isProblemLog(line)
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Color.White).padding(13.dp), horizontalArrangement = Arrangement.spacedBy(11.dp)) {
                Box(Modifier.padding(top = 7.dp).size(5.dp).background(if (problem) ConsoleColors.Error else ConsoleColors.Muted, CircleShape))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    val timestamp = line.take(8)
                    val hasTime = timestamp.matches(Regex("\\d{2}:\\d{2}:\\d{2}"))
                    if (hasTime) Text(timestamp, fontSize = 11.sp, fontFamily = FontFamily.Monospace, color = ConsoleColors.Muted)
                    SelectionContainer {
                        Text(if (hasTime) line.drop(8).trimStart() else line, fontSize = 12.sp, lineHeight = 19.sp,
                            fontFamily = FontFamily.Monospace, color = if (problem) ConsoleColors.Error else ConsoleColors.Ink)
                    }
                }
            }
        }
    }
}

private fun isProblemLog(line: String): Boolean =
    listOf("失败", "异常", "错误", "超时", "拒绝", "未就绪", "警告", "error", "exception", "warning", "failed").any { line.contains(it, ignoreCase = true) }

@Composable
fun ConfigTab(padding: PaddingValues) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { context.getSharedPreferences("config", Context.MODE_PRIVATE) }
    val cfg = remember { Config.load(prefs) }
    var serverUrl by rememberSaveable { mutableStateOf(cfg.serverUrl) }
    var username by rememberSaveable { mutableStateOf(cfg.username) }
    // 密码仅保留在界面内存中，不写入 savedInstanceState。
    var password by remember { mutableStateOf(cfg.password) }
    var passwordVisible by remember { mutableStateOf(false) }
    var deviceName by rememberSaveable { mutableStateOf(cfg.deviceName) }
    var pollSeconds by rememberSaveable { mutableStateOf(cfg.pollSeconds.toString()) }
    var autoStartOnOpen by rememberSaveable { mutableStateOf(cfg.autoStartOnOpen) }
    var autoStartOnBoot by rememberSaveable { mutableStateOf(cfg.autoStartOnBoot) }
    var autoRootAccessibility by rememberSaveable { mutableStateOf(cfg.autoRootAccessibility) }
    var showOverlay by rememberSaveable { mutableStateOf(cfg.showOverlay) }
    var rootWatchdog by rememberSaveable { mutableStateOf(cfg.rootWatchdog) }
    var msg by remember { mutableStateOf("") }
    var messageError by remember { mutableStateOf(false) }
    var testing by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)
        .verticalScroll(rememberScrollState()).padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        SectionHeading("连接平台", "一机一号")
        ConsoleCard {
            ConfigField(serverUrl, { serverUrl = it }, "服务器地址", "http://192.168.1.10:8080", KeyboardType.Uri)
            ConfigField(username, { username = it }, "执行器账号", "账号默认作为设备名")
            OutlinedTextField(value = password, onValueChange = { password = it }, label = { Text("账号密码") },
                modifier = Modifier.fillMaxWidth(), singleLine = true, shape = RoundedCornerShape(12.dp),
                visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                trailingIcon = { TextButton(onClick = { passwordVisible = !passwordVisible }) { Text(if (passwordVisible) "隐藏" else "显示", style = MaterialTheme.typography.labelMedium) } })
            ConfigField(deviceName, { deviceName = it }, "设备名称（选填）", "留空时使用账号名称")
            OutlinedButton(enabled = !testing, onClick = {
                scope.launch {
                    testing = true
                    msg = ""
                    val result = withContext(Dispatchers.IO) { runCatching { CloudClient(serverUrl.trim().trimEnd('/')).checkCredentials(username.trim(), password) } }
                    testing = false
                    messageError = result.isFailure
                    msg = result.fold({ "连接成功，账号密码正确" }, { "连接失败：${it.message}" })
                }
            }, modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp), shape = RoundedCornerShape(12.dp)) {
                if (testing) { CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp); Spacer(Modifier.width(8.dp)) }
                Text(if (testing) "正在连接平台…" else "测试连接")
            }
        }
        SectionHeading("任务执行", "云端管理执行范围")
        ConsoleCard {
            ConfigField(pollSeconds, { pollSeconds = it }, "轮询间隔（秒）", "2–60 秒", KeyboardType.Number)
            Text("请在云端「业务管理 → 绑定设备」设置执行范围。未绑定时保持在线等待，绑定后自动领取到期任务。", style = MaterialTheme.typography.bodySmall, color = ConsoleColors.Muted)
        }
        SectionHeading("启动与保活", "保存后生效")
        ConsoleCard {
            ConfigToggle("打开 APP 自动启动", "配置完整时，打开应用即准备运行。", autoStartOnOpen) { autoStartOnOpen = it }
            HorizontalDivider(color = ConsoleColors.Line)
            ConfigToggle("手机开机后自动启动", "首次解锁后启动，需允许厂商后台自启动。", autoStartOnBoot) { autoStartOnBoot = it }
            HorizontalDivider(color = ConsoleColors.Line)
            ConfigToggle("ROOT 自动开启无障碍", "启动前恢复连接；无 ROOT 或纯 HTTP 任务可关闭。", autoRootAccessibility) { autoRootAccessibility = it }
            HorizontalDivider(color = ConsoleColors.Line)
            ConfigToggle("全局悬浮窗", "运行时显示浮动面板，需在概览页授权。", showOverlay) { showOverlay = it }
            HorizontalDivider(color = ConsoleColors.Line)
            ConfigToggle("ROOT 进程守护", "异常退出后尝试恢复，手动停止会关闭守护。", rootWatchdog) { rootWatchdog = it }
        }
        if (msg.isNotEmpty()) {
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(13.dp)).background(if (messageError) ConsoleColors.ErrorSoft else ConsoleColors.SuccessSoft).padding(14.dp), horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                ConsoleIcon(if (messageError) IconKind.Alert else IconKind.Check, if (messageError) ConsoleColors.Error else ConsoleColors.Success, Modifier.size(19.dp))
                Text(msg, style = MaterialTheme.typography.bodySmall, color = if (messageError) ConsoleColors.Error else ConsoleColors.Success, modifier = Modifier.weight(1f))
            }
        }
        Button(onClick = {
            val normalizedPoll = (pollSeconds.toIntOrNull() ?: 3).coerceIn(2, 60)
            val previous = Config.load(prefs)
            val identityChanged = previous.serverUrl != serverUrl.trim().trimEnd('/') || previous.username != username.trim() ||
                previous.password != password || previous.deviceName != deviceName.trim()
            if (identityChanged) DeviceControlService.stop(context)
            Config(serverUrl = serverUrl, username = username, password = password, deviceName = deviceName,
                pollSeconds = normalizedPoll, autoStartOnOpen = autoStartOnOpen, autoStartOnBoot = autoStartOnBoot,
                autoRootAccessibility = autoRootAccessibility, showOverlay = showOverlay, rootWatchdog = rootWatchdog).save(prefs)
            pollSeconds = normalizedPoll.toString()
            messageError = false
            msg = if (identityChanged) "配置已保存；旧身份的远程调试已关闭，可在概览页重新开启" else "配置已保存"
            TaskLoopService.refreshOptions(context)
            ExecutorStartup.onConfigSaved(context)
        }, modifier = Modifier.fillMaxWidth().heightIn(min = 51.dp), shape = RoundedCornerShape(15.dp)) { Text("保存配置") }
        Text("首次使用请完成 ROOT 授权。后台自动运行还需系统允许自启动及后台运行。", style = MaterialTheme.typography.bodySmall, color = ConsoleColors.Muted, modifier = Modifier.padding(horizontal = 3.dp))
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun ConfigField(value: String, onValueChange: (String) -> Unit, label: String, hint: String, keyboardType: KeyboardType = KeyboardType.Text) {
    OutlinedTextField(value = value, onValueChange = onValueChange, label = { Text(label) },
        placeholder = { Text(hint, style = MaterialTheme.typography.bodySmall) }, modifier = Modifier.fillMaxWidth(),
        singleLine = true, shape = RoundedCornerShape(12.dp), keyboardOptions = KeyboardOptions(keyboardType = keyboardType))
}

@Composable
private fun ConfigToggle(title: String, description: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(13.dp)) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(description, style = MaterialTheme.typography.bodySmall, color = ConsoleColors.Muted)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun SectionHeading(title: String, subtitle: String) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
        Text(subtitle, style = MaterialTheme.typography.labelSmall, color = ConsoleColors.Muted)
    }
}

@Composable
private fun ConsoleCard(content: @Composable ColumnScope.() -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = Color.White), modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp), border = androidx.compose.foundation.BorderStroke(1.dp, ConsoleColors.Line)) {
        Column(Modifier.padding(17.dp), verticalArrangement = Arrangement.spacedBy(13.dp), content = content)
    }
}

@Composable
private fun StatusPill(text: String, color: Color) {
    val background = when (color) {
        ConsoleColors.Success -> ConsoleColors.SuccessSoft
        ConsoleColors.Warning -> ConsoleColors.WarningSoft
        ConsoleColors.Error -> ConsoleColors.ErrorSoft
        ConsoleColors.Primary -> ConsoleColors.PrimarySoft
        else -> ConsoleColors.Background
    }
    Row(Modifier.clip(RoundedCornerShape(6.dp)).background(background).padding(horizontal = 9.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        Box(Modifier.size(5.dp).background(color, CircleShape))
        Text(text, color = color, style = MaterialTheme.typography.labelSmall, maxLines = 1)
    }
}

@Composable
private fun IconTile(kind: IconKind) {
    Box(Modifier.size(35.dp).background(ConsoleColors.PrimarySoft, RoundedCornerShape(9.dp)), contentAlignment = Alignment.Center) {
        ConsoleIcon(kind, ConsoleColors.Primary, Modifier.size(19.dp))
    }
}

private fun openSettings(context: Context, action: String, uri: Uri? = null) {
    try { context.startActivity(Intent(action, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    catch (e: Exception) { Toast.makeText(context, "打开系统设置失败：${e.message}", Toast.LENGTH_SHORT).show() }
}

private enum class IconKind { Dashboard, Logs, Settings, Check, Alert, Layers, Task, Accessibility, Window, Shield, Search }

/** 线性图标由 Canvas 绘制，无额外图标依赖，相邻文字提供名称。 */
@Composable
private fun ConsoleIcon(kind: IconKind, color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val unit = size.minDimension / 24f
        val stroke = 1.7f * unit
        fun point(x: Float, y: Float) = Offset(x * unit, y * unit)
        fun line(x1: Float, y1: Float, x2: Float, y2: Float) = drawLine(color, point(x1, y1), point(x2, y2), stroke, StrokeCap.Round)
        fun rect(x: Float, y: Float, w: Float, h: Float) = drawRoundRect(color, point(x, y), Size(w * unit, h * unit), CornerRadius(2f * unit), style = Stroke(stroke))
        when (kind) {
            IconKind.Dashboard -> { rect(3f, 3f, 7f, 7f); rect(14f, 3f, 7f, 7f); rect(3f, 14f, 7f, 7f); rect(14f, 14f, 7f, 7f) }
            IconKind.Logs -> { rect(4f, 3f, 16f, 18f); line(8f, 8f, 16f, 8f); line(8f, 12f, 16f, 12f); line(8f, 16f, 13f, 16f) }
            IconKind.Settings -> { line(4f, 6f, 20f, 6f); line(4f, 12f, 20f, 12f); line(4f, 18f, 20f, 18f); drawCircle(color, 2f * unit, point(9f, 6f)); drawCircle(color, 2f * unit, point(16f, 12f)); drawCircle(color, 2f * unit, point(8f, 18f)) }
            IconKind.Check -> { drawCircle(color, 9f * unit, point(12f, 12f), style = Stroke(stroke)); line(7.5f, 12f, 10.5f, 15f); line(10.5f, 15f, 16.5f, 9f) }
            IconKind.Alert -> { drawCircle(color, 9f * unit, point(12f, 12f), style = Stroke(stroke)); line(12f, 7f, 12f, 12f); drawCircle(color, 1f * unit, point(12f, 16f)) }
            IconKind.Layers -> { line(3f, 7f, 12f, 2f); line(12f, 2f, 21f, 7f); line(21f, 7f, 12f, 12f); line(12f, 12f, 3f, 7f); line(3f, 12f, 12f, 17f); line(12f, 17f, 21f, 12f); line(3f, 17f, 12f, 22f); line(12f, 22f, 21f, 17f) }
            IconKind.Task -> { rect(5f, 4f, 14f, 17f); line(9f, 3f, 15f, 3f); line(9f, 10f, 15f, 10f); line(9f, 15f, 13f, 15f) }
            IconKind.Accessibility -> { drawCircle(color, 2.2f * unit, point(12f, 4.5f), style = Stroke(stroke)); line(4f, 9f, 20f, 9f); line(12f, 8f, 12f, 14f); line(12f, 14f, 7f, 21f); line(12f, 14f, 17f, 21f) }
            IconKind.Window -> { rect(3f, 4f, 18f, 16f); line(3f, 9f, 21f, 9f); drawCircle(color, .8f * unit, point(6f, 6.5f)); drawCircle(color, .8f * unit, point(9f, 6.5f)) }
            IconKind.Shield -> { line(12f, 2f, 20f, 6f); line(20f, 6f, 19f, 15f); line(19f, 15f, 12f, 22f); line(12f, 22f, 5f, 15f); line(5f, 15f, 4f, 6f); line(4f, 6f, 12f, 2f); line(8f, 12f, 11f, 15f); line(11f, 15f, 16f, 9f) }
            IconKind.Search -> { drawCircle(color, 6.5f * unit, point(10f, 10f), style = Stroke(stroke)); line(15f, 15f, 21f, 21f) }
        }
    }
}
