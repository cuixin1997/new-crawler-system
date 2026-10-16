package com.crawler.executor

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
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
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        setContent { ExecutorApp() }
    }
}

@Composable
fun ExecutorApp() {
    var tab by remember { mutableIntStateOf(0) }
    val state by ExecutorState.ui.collectAsState()
    val context = LocalContext.current

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        topBar = {
            Column {
                Row(modifier = Modifier.padding(16.dp)) {
                    Text("爬虫执行器", style = MaterialTheme.typography.titleLarge)
                    Spacer(Modifier.width(12.dp))
                    Text(
                        when {
                            state.running && state.currentTask.isNotEmpty() -> "执行中"
                            state.running -> "运行中"
                            else -> "已停止"
                        },
                        color = if (state.running) Color(0xFF2E7D32) else Color.Gray,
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
                onStart = { TaskLoopService.start(context) },
                onStop = { TaskLoopService.stop(context) },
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
        CapabilityCard()
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(onClick = onStart, enabled = !state.running) { Text("启动执行器") }
            OutlinedButton(onClick = onStop, enabled = state.running) { Text("停止") }
        }
    }
}

@Composable
fun CapabilityCard() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var refresh by remember { mutableIntStateOf(0) }
    var rootBusy by remember { mutableStateOf(false) }
    var rootResult by remember { mutableStateOf<RootAccessibility.Result?>(null) }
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
                enabled = !a11y && !rootBusy,
                onClick = {
                    rootBusy = true
                    rootResult = null
                    scope.launch {
                        try {
                            rootResult = withContext(Dispatchers.IO) {
                                RootAccessibility.enable(context.applicationContext).also {
                                    ExecutorState.log(it.message)
                                }
                            }
                            refresh++
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            val failure = RootAccessibility.Result(false, "ROOT 开启过程失败，请检查 ROOT 管理器和系统无障碍设置")
                            rootResult = failure
                            ExecutorState.log(failure.message)
                        } finally {
                            rootBusy = false
                        }
                    }
                },
            ) { Text(if (rootBusy) "正在请求 ROOT 并等待连接…" else "ROOT 开启无障碍") }
            if (rootBusy) {
                Text("首次使用请在 ROOT 授权弹窗中允许本 APP；授权及连接最多等待 30 秒")
            }
            rootResult?.let { result ->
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
    var msg by remember { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(padding)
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
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(onClick = {
                if (serverUrl.isBlank() || username.isBlank() || taskIds.isBlank()) {
                    msg = "服务器地址 / 账号 / 任务编号不能为空"
                    return@Button
                }
                Config(serverUrl, username, password, deviceName, taskIds, pollSeconds.toIntOrNull() ?: 3)
                    .save(prefs)
                msg = "已保存"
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
