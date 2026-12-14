package dev.hongguo.enhancer

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.DropdownArrowEndAction
import top.yukonga.miuix.kmp.basic.DropdownImpl
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.ListPopupColumn
import top.yukonga.miuix.kmp.basic.PopupPositionProvider
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.extra.SuperArrow
import top.yukonga.miuix.kmp.extra.SuperDialog
import top.yukonga.miuix.kmp.extra.SuperListPopup
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController

class SettingsActivity : ComponentActivity() {
    private val ui = Handler(Looper.getMainLooper())
    private val saveInput = Runnable { applyCustom(showError = true) }
    private val refreshActive = object : Runnable {
        override fun run() {
            activeAlgorithm = runCatching {
                contentResolver.query(Settings.ACTIVE_URI, null, null, null, null)?.use { cursor ->
                    if (!cursor.moveToFirst()) return@use null
                    if (cursor.isNull(0)) {
                        val module = cursor.getColumnIndex("module")
                        return@use if (module >= 0 && !cursor.isNull(module)) {
                            "红果已加载 ${cursor.getString(module)}"
                        } else null
                    }
                    val state = if (cursor.columnCount > 1 && cursor.getInt(1) == 1) "正在处理" else "最近 5 分钟"
                    "$state · ${cursor.getString(0)}"
                }
            }.getOrNull()
            ui.postDelayed(this, 600)
        }
    }
    private var settings by mutableStateOf(Settings.DEFAULT)
    private var customSelected by mutableStateOf(false)
    private var customInput by mutableStateOf(TextFieldValue())
    private var customInvalid by mutableStateOf(false)
    private var focusCustom by mutableStateOf(false)
    private var activeAlgorithm by mutableStateOf<String?>(null)
    private var paired by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Diagnostics.attach(application)
        val preferences = Settings.preferences(this)
        settings = Settings.read(preferences)
        customSelected = preferences.getBoolean(CUSTOM, settings.input() !in INPUTS)
        val restoredDraft = if (customSelected) savedInstanceState?.getString(CUSTOM_DRAFT) else null
        setInputText(restoredDraft ?: settings.input().toString())
        try {
            grantUriPermission(Settings.TARGET, Settings.URI, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: RuntimeException) {
            // The provider also grants access to the verified host package.
        }

        enableEdgeToEdge()
        setContent {
            MiuixTheme(controller = remember { ThemeController() }) {
                SettingsPage()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        paired = RemotePreferences.read(this).paired()
        ui.post(refreshActive)
    }

    override fun onStop() {
        super.onStop()
        ui.removeCallbacks(refreshActive)
        ui.removeCallbacks(saveInput)
        if (customSelected) applyCustom(showError = false)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (customSelected) outState.putString(CUSTOM_DRAFT, customInput.text)
    }

    @Composable
    private fun SettingsPage() {
        val showDiagnostics = remember { mutableStateOf(false) }
        val showRemote = remember { mutableStateOf(false) }
        val showCheck = remember { mutableStateOf(false) }
        Scaffold { insets ->
            Box(
                modifier = Modifier.fillMaxSize().padding(insets).consumeWindowInsets(insets).imePadding(),
                contentAlignment = Alignment.TopCenter,
            ) {
                Column(
                    modifier = Modifier.widthIn(max = 600.dp).fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(start = 20.dp, end = 20.dp, top = 28.dp, bottom = 24.dp),
                ) {
                    Text(
                        text = if (BuildConfig.PROBE_ONLY) "红果视频增强 · 诊断版" else "红果视频增强",
                        modifier = Modifier.padding(start = 2.dp, bottom = 20.dp).semantics { heading() },
                        fontSize = 28.sp,
                        fontWeight = FontWeight.Medium,
                        color = MiuixTheme.colorScheme.onSurface,
                    )
                    if (BuildConfig.PROBE_ONLY) {
                        Text("本包只记录播放器接口，不会开启增强。日常播放请安装普通版。",
                            modifier = Modifier.padding(bottom = 12.dp))
                    }

                    Card(modifier = Modifier.fillMaxWidth(), insideMargin = PaddingValues(0.dp)) {
                        val model = settings.model()
                        val input = settings.input()
                        val outputIndex = OUTPUTS.indexOf(settings.output())
                        val statusIndex = if (settings.detailed()) 1 else 0
                        val fallback = settings.fsrcnnFallback()
                        val algorithm = if (model.isRemote() && !paired && !BuildConfig.PROBE_ONLY) {
                            "尚未配对，当前使用手机处理。请打开「超分服务器」完成配对"
                        } else activeAlgorithm
                        OptionRow(
                            title = "超分模型",
                            value = model.label,
                            items = MODEL_LABELS,
                            selected = MODELS.indexOf(model),
                            status = algorithm ?: "最近 5 分钟未收到红果记录，请检查 LSPosed 作用域并重启红果",
                        ) { updateSettings(model = MODELS[it]) }
                        SettingsDivider()
                        OptionRow(
                            title = "输入下采样",
                            value = if (customSelected) "自定义 · ${input}p" else "${input}p",
                            items = INPUT_LABELS,
                            selected = if (customSelected) INPUTS.size else INPUTS.indexOf(input),
                            onSelect = ::chooseInput,
                        )
                        if (customSelected) CustomInputField()
                        SettingsDivider()
                        OptionRow("超分输出", OUTPUT_LABELS[outputIndex], OUTPUT_LABELS, outputIndex) {
                            updateSettings(output = OUTPUTS[it])
                        }
                        SettingsDivider()
                        OptionRow("超分遇到问题时", FALLBACK_LABELS[fallback], FALLBACK_LABELS, fallback) {
                            updateSettings(fsrcnnFallback = it)
                        }
                        SettingsDivider()
                        OptionRow("状态指示器", STATUS_LABELS[statusIndex], STATUS_LABELS, statusIndex) {
                            updateSettings(detailed = it == 1)
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    Card(modifier = Modifier.fillMaxWidth(), insideMargin = PaddingValues(0.dp)) {
                        SuperArrow(title = "超分服务器", onClick = { showRemote.value = true })
                        SettingsDivider()
                        SuperArrow(title = "本机渲染自检", onClick = { showCheck.value = true })
                        SettingsDivider()
                        SuperArrow(title = "诊断日志", onClick = { showDiagnostics.value = true })
                    }
                }
            }

            if (showRemote.value) RemoteSettings(showRemote)
            if (showCheck.value) {
                var result by remember { mutableStateOf<String?>(null) }
                LaunchedEffect(Unit) {
                    val current = settings
                    result = withContext(Dispatchers.IO) { RenderCheck.run(applicationContext, current) }
                }
                SuperDialog(show = showCheck, title = "本机渲染自检", onDismissRequest = { showCheck.value = false }) {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(result ?: "正在用测试图检查视频输入、模型和画面输出…")
                        Text("只测试本机渲染，不读取红果内容，也不连接服务器。播放器是否接入可查看诊断日志。")
                        TextButton("关闭", onClick = { showCheck.value = false })
                    }
                }
            }

            var log by remember { mutableStateOf<DiagnosticLog?>(null) }
            LaunchedEffect(showDiagnostics.value) {
                if (showDiagnostics.value) {
                    log = withContext(Dispatchers.IO) {
                        try {
                            DiagnosticLog(LocalLog.contents(this@SettingsActivity))
                        } catch (_: IOException) {
                            DiagnosticLog(contents = null)
                        }
                    }
                }
            }
            SuperDialog(
                show = showDiagnostics,
                title = "诊断日志",
                onDismissRequest = { showDiagnostics.value = false },
                onDismissFinished = { log = null },
            ) {
                DiagnosticsContent(
                    log = log,
                    onClose = { showDiagnostics.value = false },
                    onCopy = { contents ->
                        getSystemService(ClipboardManager::class.java)
                            .setPrimaryClip(ClipData.newPlainText("红果超分诊断日志", contents))
                        showDiagnostics.value = false
                    },
                    onClear = {
                        LocalLog.clear(this@SettingsActivity)
                        showDiagnostics.value = false
                    },
                )
            }
        }
    }

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    private fun RemoteSettings(show: androidx.compose.runtime.MutableState<Boolean>) {
        val saved = remember { RemotePreferences.read(this) }
        var host by remember { mutableStateOf(saved.host()) }
        var port by remember { mutableStateOf(saved.port().toString()) }
        var pin by remember { mutableStateOf(saved.fingerprint()) }
        var secret by remember { mutableStateOf(saved.secret()) }
        val profiles = listOf(360, 540, 720)
        var profile by remember { mutableStateOf(saved.profile()) }
        var upload by remember { mutableStateOf(saved.uploadMbps().takeIf { it > 0 }?.toString().orEmpty()) }
        var download by remember { mutableStateOf(saved.downloadMbps().takeIf { it > 0 }?.toString().orEmpty()) }
        var status by remember { mutableStateOf("") }
        var checking by remember { mutableStateOf(false) }
        val scope = rememberCoroutineScope()

        fun enteredPreferences(): RemotePreferences? {
            val up = if (upload.isBlank()) 0 else upload.trim().toIntOrNull() ?: -1
            val down = if (download.isBlank()) 0 else download.trim().toIntOrNull() ?: -1
            val preferences = RemotePreferences(
                host.trim(), port.trim().toIntOrNull() ?: 0,
                pin.trim().replace(":", ""), secret.trim(), profile, up, down,
            )
            if (!preferences.paired()) {
                status = if (up !in 0..64 || down !in 0..64) "码率需为 1–64 Mbps，留空自动"
                    else "请核对主机地址、端口、各含 64 个十六进制字符的证书指纹与密钥"
                return null
            }
            return preferences
        }

        SuperDialog(show = show, title = "超分服务器", onDismissRequest = { show.value = false }) {
            Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("输入 Mac 或 RTX 主机地址。USB 转发可填写 127.0.0.1。仅选择远程模型时发送视频帧。")
                TextField(value = host, onValueChange = { host = it }, label = "服务器地址", singleLine = true)
                TextField(value = port, onValueChange = { port = it }, label = "端口", singleLine = true)
                TextField(value = pin, onValueChange = { pin = it }, label = "证书 SHA-256", singleLine = true)
                TextField(
                    value = secret, onValueChange = { secret = it }, label = "配对密钥", singleLine = true,
                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                )
                OptionRow("远程输入上限", "${profile}p", profiles.map { "${it}p" },
                    profiles.indexOf(profile).coerceAtLeast(0)) { profile = profiles[it] }
                TextField(value = upload, onValueChange = { upload = it }, label = "上传 Mbps（留空自动）", singleLine = true)
                TextField(value = download, onValueChange = { download = it }, label = "回传 Mbps（留空自动）", singleLine = true)
                Text("当前为低缓冲模式。延迟缓冲需要验证红果的音频时钟。")
                if (status.isNotEmpty()) Text(status)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(text = "查找局域网 Mac", onClick = {
                        status = "正在查找局域网 Mac…"
                        RemoteDiscovery.scan(this@SettingsActivity) { address, number ->
                            host = address
                            port = number.toString()
                            status = "已找到 Mac，请核对证书和配对密钥"
                        }
                        ui.postDelayed({
                            if (status == "正在查找局域网 Mac…") status = "没有发现 Mac，可手动输入地址"
                        }, 6500)
                    })
                    TextButton(text = "测试配对", enabled = !checking, onClick = {
                        val prefs = enteredPreferences() ?: return@TextButton
                        checking = true
                        status = "正在验证证书和配对密钥…"
                        scope.launch {
                            val message = withContext(Dispatchers.IO) { prefs.checkPairing() }
                            checking = false
                            status = if (enteredPreferences() == prefs) message else "配置已修改，请重新测试配对"
                        }
                    })
                    TextButton(text = "撤销配对", onClick = {
                        RemotePreferences("", RemotePreferences.PORT, "", "", 540, 0, 0).save(this@SettingsActivity)
                        paired = false
                        show.value = false
                    })
                    TextButton(text = "保存", onClick = {
                        val preferences = enteredPreferences() ?: return@TextButton
                        preferences.save(this@SettingsActivity)
                        paired = true
                        show.value = false
                    })
                }
            }
        }
    }

    @Composable
    private fun CustomInputField() {
        val requester = remember { FocusRequester() }
        val focus = LocalFocusManager.current
        val keyboard = LocalSoftwareKeyboardController.current
        LaunchedEffect(focusCustom) {
            if (focusCustom) {
                requester.requestFocus()
                keyboard?.show()
                focusCustom = false
            }
        }

        Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp)) {
            TextField(
                value = customInput,
                onValueChange = { value ->
                    if (value.text != customInput.text) {
                        ui.removeCallbacks(saveInput)
                        ui.postDelayed(saveInput, 300)
                    }
                    customInput = value
                },
                modifier = Modifier.fillMaxWidth().focusRequester(requester).semantics {
                    contentDescription = "自定义输入分辨率"
                    if (customInvalid) error(INVALID_INPUT)
                },
                label = "最低 540p",
                useLabelAsPlaceholder = true,
                singleLine = true,
                borderColor = if (customInvalid) MiuixTheme.colorScheme.error else MiuixTheme.colorScheme.primary,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = {
                    ui.removeCallbacks(saveInput)
                    if (applyCustom(showError = true)) {
                        keyboard?.hide()
                        focus.clearFocus()
                    }
                }),
            )
            if (customInvalid) {
                Text(INVALID_INPUT, Modifier.padding(top = 4.dp), color = MiuixTheme.colorScheme.error, fontSize = 13.sp)
            }
        }
    }

    private fun chooseInput(index: Int) {
        ui.removeCallbacks(saveInput)
        customSelected = index == INPUTS.size
        Settings.preferences(this).edit().putBoolean(CUSTOM, customSelected).apply()
        customInvalid = false
        focusCustom = customSelected
        if (customSelected) {
            setInputText(settings.input().toString())
        } else {
            val input = INPUTS[index]
            setInputText(input.toString())
            updateSettings(input = input)
        }
    }

    private fun setInputText(text: String) {
        customInput = TextFieldValue(text, selection = TextRange(text.length))
    }

    private fun applyCustom(showError: Boolean): Boolean {
        if (!customSelected) return false
        val value = customInput.text.trim().toIntOrNull()
        if (value == null || value < 540) {
            if (showError) customInvalid = true
            return false
        }
        customInvalid = false
        updateSettings(input = value)
        return true
    }

    private fun updateSettings(
        model: UpscaleModel = settings.model(),
        input: Int = settings.input(),
        output: Int = settings.output(),
        detailed: Boolean = settings.detailed(),
        fsrcnnFallback: Int = settings.fsrcnnFallback(),
    ) {
        val next = Settings(model, input, output, detailed, fsrcnnFallback)
        if (next == settings) return
        settings = next
        next.save(this)
    }

    private companion object {
        val INPUTS = listOf(540, 720, 1080)
        val OUTPUTS = listOf(1080, 1440, 2160, 0)
        val MODELS = UpscaleModel.values().toList()
        val MODEL_LABELS = MODELS.map { it.label }
        val FALLBACK_LABELS = listOf("保持当前模型", "FSR 1", "原画")
        val INPUT_LABELS = listOf("540p", "720p", "1080p", "自定义")
        val OUTPUT_LABELS = listOf("1080p", "1440p", "2160p", "屏幕上限")
        val STATUS_LABELS = listOf("简洁", "详细")
        const val CUSTOM = "customInputSelected"
        const val CUSTOM_DRAFT = "customInputDraft"
        const val INVALID_INPUT = "请输入 540 或以上的整数"
    }
}

@Composable
private fun SettingsDivider() {
    HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
}

@Composable
private fun OptionRow(
    title: String,
    value: String,
    items: List<String>,
    selected: Int,
    status: String? = null,
    onSelect: (Int) -> Unit,
) {
    val expanded = remember { mutableStateOf(false) }
    val select: (Int) -> Unit = { index ->
        expanded.value = false
        onSelect(index)
    }
    Box(Modifier.fillMaxWidth()) {
        BasicComponent(
            modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp),
            insideMargin = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            onClick = { expanded.value = true },
            endActions = { DropdownArrowEndAction(MiuixTheme.colorScheme.onSurfaceVariantActions) },
        ) {
            Text(title, fontSize = 16.sp, fontWeight = FontWeight.Medium, color = MiuixTheme.colorScheme.onSurface)
            Text(value, Modifier.padding(top = 2.dp), fontSize = 14.sp, color = MiuixTheme.colorScheme.onSurfaceSecondary)
            if (status != null) {
                Text(status, Modifier.padding(top = 2.dp), fontSize = 13.sp, color = MiuixTheme.colorScheme.primary)
            }
        }
        SuperListPopup(
            show = expanded,
            alignment = PopupPositionProvider.Align.End,
            onDismissRequest = { expanded.value = false },
        ) {
            ListPopupColumn {
                items.forEachIndexed { index, item ->
                    val checked = selected == index
                    Box(
                        modifier = Modifier.clearAndSetSemantics {
                            text = AnnotatedString(item)
                            role = Role.RadioButton
                            this.selected = checked
                            onClick {
                                select(index)
                                true
                            }
                        },
                        propagateMinConstraints = true,
                    ) {
                        DropdownImpl(
                            text = item,
                            optionSize = items.size,
                            isSelected = checked,
                            index = index,
                            onSelectedIndexChange = select,
                        )
                    }
                }
            }
        }
    }
}

private data class DiagnosticLog(val contents: String?) {
    val message: String
        get() = when {
            contents == null -> "读取日志失败"
            contents.isEmpty() -> "暂无日志"
            else -> contents
        }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DiagnosticsContent(log: DiagnosticLog?, onClose: () -> Unit, onCopy: (String) -> Unit, onClear: () -> Unit) {
    val scroll = rememberScrollState()
    val maxScroll = scroll.maxValue
    LaunchedEffect(log, maxScroll) {
        if (log != null && maxScroll in 1 until Int.MAX_VALUE) scroll.scrollTo(maxScroll)
    }
    Column(Modifier.heightIn(max = 400.dp)) {
        SelectionContainer(Modifier.weight(1f, fill = false)) {
            Box(Modifier.fillMaxWidth().heightIn(max = 320.dp).verticalScroll(scroll)) {
                Text(log?.message ?: "正在读取日志…", fontFamily = FontFamily.Monospace, fontSize = 11.sp)
            }
        }
        Spacer(Modifier.height(12.dp))
        val contents = log?.contents.orEmpty()
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            TextButton("清空", enabled = contents.isNotEmpty(), onClick = onClear)
            TextButton("关闭", onClick = onClose)
            TextButton("复制全部", enabled = contents.isNotEmpty(), onClick = { onCopy(contents) })
        }
    }
}
