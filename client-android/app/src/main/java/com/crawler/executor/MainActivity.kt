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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 主界面：状态 / 日志 / 配置 三个页签 */
class MainActivity : ComponentActivity() {

    private val notifPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 主界面固定使用浅色主题；透明系统栏配深色图标，避免白色图标淹没在背景中。
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.BLACK),
            navigationBarStyle = SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.BLACK),
        )
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        setContent { ExecutorApp() }
        ExecutorStartup.onAppOpened(applicationContext)
    }
}

@Composable
fun ExecutorApp() {
    var tab by remember { mutableIntStateOf(0) }
    val state by ExecutorState.ui.collectAsState()
    val context = LocalContext.current

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            // 自定义 topBar 不会像 Material TopAppBar 那样自动处理刘海和状态栏。
            Column(Modifier.windowInsetsPadding(
                WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
            )) {
                Row(modifier = Modifier.padding(16.dp)) {
                    Text("爬虫执行器", style = MaterialTheme.typography.titleLarge)
                    Spacer(Modifier.width(12.dp))
                    Text(
                        when {
                            state.preparing -> "准备中"
                            state.running && state.currentTask.isNotEmpty() -> "执行中"
                            state.running -> "运行中"
                            else -> "已停止"
                        },
                        color = when {
                            state.preparing -> Color(0xFFB36B00)
                            state.running -> Color(0xFF2E7D32)
                            else -> Color.Gray
                        },
                        style = MaterialTheme.typography.titleMedium,
                    )
                }
                TabRow(selectedTabIndex = tab) {
                    listOf("状态", "日志", "配置").forEachIndexed { i, label ->
                        Tab(selected = tab == i, onClick = { tab = i }, text = { Text(label) })
                    }
                }
            }
        },
    ) { padding ->
        when (tab) {
            0 -> StatusTab(
                state, padding,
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
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(padding)
            .consumeWindowInsets(padding)
            .padding(16.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Card {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("状态：${state.status}")
                if (state.currentTask.isNotEmpty()) Text("当前任务：${state.currentTask}")
                Text("成功 ${state.taskOk} 次 · 失败 ${state.taskFail} 次")
            }
        }
        CapabilityCard(state)
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(onClick = onStart, enabled = !state.running && !state.preparing) {
                Text(if (state.preparing) "正在准备…" else "启动执行器")
            }
            OutlinedButton(onClick = onStop, enabled = state.running || state.preparing) { Text("停止") }
        }
    }
}

@Composable
fun CapabilityCard(state: ExecutorState.Ui) {
    val context = LocalContext.current
    var refresh by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1000)
            refresh++
        }
    }
    Card {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("能力服务", style = MaterialTheme.typography.titleMedium)
            val (a11y, a11yReason) = remember(refresh) { AccessibilityBridge.ready(context) }
            Text(
                if (a11y) "无障碍：已连接，可供声明 accessibility 的脚本使用"
                else "无障碍：未就绪（$a11yReason）",
                color = if (a11y) Color(0xFF2E7D32) else Color(0xFFB36B00),
            )
            OutlinedButton(
                enabled = !a11y && !state.preparing,
                onClick = { ExecutorStartup.enableRootOnly(context) },
            ) { Text(if (state.preparing) "正在准备并等待连接…" else "ROOT 开启无障碍") }
            if (state.preparing) {
                Text("首次使用请在 ROOT 授权弹窗中允许本 APP；授权及连接最多等待 30 秒")
            }
            state.rootResult?.let { result ->
                Text(
                    result.message,
                    color = if (result.connected) Color(0xFF2E7D32) else Color(0xFFB36B00),
                )
            }
            val hook = remember(refresh) { HookReceiver.started }
            val recentHook = remember(refresh) { HookReceiver.lastApp }
            val buffered = remember(refresh) { HookReceiver.bufferedCount() }
            Text(
                if (hook) "HOOK 接收通道：已监听（缓冲 $buffered 条；${if (recentHook.isEmpty()) "尚未收到流量" else "最近收到 $recentHook 的流量"}；需在目标 App 验证注入）"
                else "HOOK 接收通道：未运行（启动执行器后开启）",
                color = if (hook) Color(0xFF2E7D32) else Color(0xFFB36B00),
            )
            val overlayAllowed = remember(refresh) { Settings.canDrawOverlays(context) }
            Text(
                if (overlayAllowed) "悬浮窗权限：已允许"
                else "悬浮窗权限：未允许",
                color = if (overlayAllowed) Color(0xFF2E7D32) else Color(0xFFB36B00),
            )
            if (!overlayAllowed) {
                OutlinedButton(onClick = {
                    try {
                        context.startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:${context.packageName}"),
                            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    } catch (e: Exception) {
                        Toast.makeText(context, "打开悬浮窗设置失败：${e.message}", Toast.LENGTH_SHORT).show()
                    }
                }) { Text("授权悬浮窗") }
            }
            Text(state.watchdogStatus)
            Text("ROOT 守护约 2 秒检查进程；手动停止会关闭守护", style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = {
                try {
                    context.startActivity(
                        android.content.Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
                            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                } catch (e: Exception) {
                    Toast.makeText(context, "打开系统设置失败：${e.message}", Toast.LENGTH_SHORT).show()
                }
            }) { Text("打开系统无障碍设置") }
        }
    }
}

@Composable
fun LogTab(state: ExecutorState.Ui, padding: PaddingValues) {
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(padding)
            .consumeWindowInsets(padding)
            .padding(horizontal = 12.dp),
    ) {
        if (state.logs.isEmpty()) {
            item { Text("暂无日志", color = Color.Gray, modifier = Modifier.padding(16.dp)) }
        }
        items(state.logs.asReversed()) { line ->
            Text(
                line, fontSize = 13.sp, fontFamily = FontFamily.Monospace,
                modifier = Modifier.padding(vertical = 2.dp),
            )
        }
        item { Spacer(Modifier.height(24.dp)) }
    }
}

@Composable
fun ConfigTab(padding: PaddingValues) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { context.getSharedPreferences("config", Context.MODE_PRIVATE) }
    val cfg = remember { Config.load(prefs) }
    var serverUrl by remember { mutableStateOf(cfg.serverUrl) }
    var username by remember { mutableStateOf(cfg.username) }
    var password by remember { mutableStateOf(cfg.password) }
    var deviceName by remember { mutableStateOf(cfg.deviceName) }
    var taskIds by remember { mutableStateOf(cfg.taskIds) }
    var pollSeconds by remember { mutableStateOf(cfg.pollSeconds.toString()) }
    var autoStartOnOpen by remember { mutableStateOf(cfg.autoStartOnOpen) }
    var autoStartOnBoot by remember { mutableStateOf(cfg.autoStartOnBoot) }
    var autoRootAccessibility by remember { mutableStateOf(cfg.autoRootAccessibility) }
    var showOverlay by remember { mutableStateOf(cfg.showOverlay) }
    var rootWatchdog by remember { mutableStateOf(cfg.rootWatchdog) }
    var msg by remember { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(padding)
            .consumeWindowInsets(padding)
            .padding(16.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        OutlinedTextField(
            value = serverUrl, onValueChange = { serverUrl = it },
            label = { Text("服务器地址（如 http://192.168.1.10:8080）") },
            modifier = Modifier.fillMaxWidth(), singleLine = true,
        )
        OutlinedTextField(
            value = username, onValueChange = { username = it },
            label = { Text("账号（一机一号，默认即设备名）") },
            modifier = Modifier.fillMaxWidth(), singleLine = true,
        )
        OutlinedTextField(
            value = password, onValueChange = { password = it },
            label = { Text("密码") },
            modifier = Modifier.fillMaxWidth(), singleLine = true,
        )
        OutlinedTextField(
            value = deviceName, onValueChange = { deviceName = it },
            label = { Text("设备名（可空，默认用账号名）") },
            modifier = Modifier.fillMaxWidth(), singleLine = true,
        )
        OutlinedTextField(
            value = taskIds, onValueChange = { taskIds = it },
            label = { Text("关注的跟任务编号（逗号分隔，如 12,15）") },
            modifier = Modifier.fillMaxWidth(), singleLine = true,
        )
        OutlinedTextField(
            value = pollSeconds, onValueChange = { pollSeconds = it },
            label = { Text("轮询间隔秒数（2-60）") },
            modifier = Modifier.fillMaxWidth(), singleLine = true,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("打开 APP 自动启动执行器", modifier = Modifier.weight(1f))
            Switch(checked = autoStartOnOpen, onCheckedChange = { autoStartOnOpen = it })
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("手机开机后自动启动执行器", modifier = Modifier.weight(1f))
            Switch(checked = autoStartOnBoot, onCheckedChange = { autoStartOnBoot = it })
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("启动前用 ROOT 自动开启无障碍", modifier = Modifier.weight(1f))
            Switch(checked = autoRootAccessibility, onCheckedChange = { autoRootAccessibility = it })
        }
        Text("无 ROOT 或只运行 HTTP 脚本时，可关闭自动开启无障碍。修改后请保存配置。")
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("显示全局悬浮窗", modifier = Modifier.weight(1f))
            Switch(checked = showOverlay, onCheckedChange = { showOverlay = it })
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("ROOT 进程守护", modifier = Modifier.weight(1f))
            Switch(checked = rootWatchdog, onCheckedChange = { rootWatchdog = it })
        }
        Text("悬浮窗需在状态页授权。ROOT 守护约 2 秒检查进程，异常退出后尝试恢复；手动停止会关闭守护。")
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(onClick = {
                Config(
                    serverUrl = serverUrl,
                    username = username,
                    password = password,
                    deviceName = deviceName,
                    taskIds = taskIds,
                    pollSeconds = (pollSeconds.toIntOrNull() ?: 3).coerceIn(2, 60),
                    autoStartOnOpen = autoStartOnOpen,
                    autoStartOnBoot = autoStartOnBoot,
                    autoRootAccessibility = autoRootAccessibility,
                    showOverlay = showOverlay,
                    rootWatchdog = rootWatchdog,
                ).save(prefs)
                msg = "已保存"
                TaskLoopService.refreshOptions(context)
                ExecutorStartup.onConfigSaved(context)
            }) { Text("保存配置") }
            OutlinedButton(onClick = {
                scope.launch {
                    msg = withContext(Dispatchers.IO) {
                        try {
                            CloudClient(serverUrl.trim().trimEnd('/')).login(username.trim(), password)
                            "连接成功，账号密码正确"
                        } catch (e: Exception) {
                            "连接失败：${e.message}"
                        }
                    }
                }
            }) { Text("测试连接") }
        }
        if (msg.isNotEmpty()) Text(msg, color = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.height(24.dp))
    }
}
