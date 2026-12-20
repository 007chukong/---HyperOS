package io.github.hyperisland.compose.page.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.hyperisland.R
import io.github.hyperisland.compose.component.AppCard
import io.github.hyperisland.compose.component.BarBackdropContent
import io.github.hyperisland.compose.component.BarBlurHost
import io.github.hyperisland.compose.component.LocalRootBottomBarPadding
import io.github.hyperisland.compose.component.PageSearchField
import io.github.hyperisland.compose.component.PageTopAppBar
import io.github.hyperisland.compose.component.PreferenceSwitch
import io.github.hyperisland.compose.component.PageTopBarIconButton
import io.github.hyperisland.compose.component.SectionTitle
import io.github.hyperisland.compose.component.imageVector
import io.github.hyperisland.compose.data.FlutterPrefsRepository
import io.github.hyperisland.compose.data.InstalledApp
import io.github.hyperisland.compose.data.InstalledAppsRepository
import io.github.hyperisland.compose.data.rememberBooleanPreference
import io.github.hyperisland.quickreply.QuickReplyPolicy
import io.github.hyperisland.quickreply.WakeReceiver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.CircularProgressIndicator
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.PullToRefresh
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Back
import top.yukonga.miuix.kmp.icon.symbol.Settings
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 「轻回」设置页。
 *
 * 三层闸门：总开关 → 按应用独立开关 → 正常放行；金融 / 社交聊天类硬性排除、灰显不可开启。
 * 这一页只写配置，实际放行判定在 SystemUI 侧（[QuickReplyPolicy]），并仅在用户点击「回复」后
 * 由 Root 子进程做窗口调整与输入注入——本模块从不向任何业务 APP 进程注入代码。
 */
@Composable
internal fun QuickReplyPage(
    prefs: FlutterPrefsRepository,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val appsRepository = remember(context) { InstalledAppsRepository(context.applicationContext) }
    val scope = rememberCoroutineScope()
    val scrollBehavior = MiuixScrollBehavior()

    val masterState = rememberBooleanPreference(prefs, QuickReplyPolicy.KEY_ENABLED, false)
    val wechatState = rememberBooleanPreference(prefs, QuickReplyPolicy.KEY_WECHAT, false)
    val master by masterState

    var apps by remember { mutableStateOf(appsRepository.cachedApps()) }
    var initialLoading by remember { mutableStateOf(apps.isEmpty()) }
    var refreshing by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var revision by remember { mutableIntStateOf(0) }

    // 白名单变化时（含其它页面写入）刷新本页选中状态；
    // 开关变化时同步 WakeReceiver 的组件启用状态（总开关关着它就是禁用的）。
    DisposableEffect(prefs) {
        val unregister = prefs.addChangeListener { key ->
            when (key) {
                QuickReplyPolicy.KEY_PACKAGES -> {
                    revision++
                    WakeReceiver.sync(context.applicationContext)
                }
                QuickReplyPolicy.KEY_ENABLED, QuickReplyPolicy.KEY_WECHAT ->
                    WakeReceiver.sync(context.applicationContext)
            }
        }
        // 首次进入也同步一次，纠正历史遗留的组件状态。
        WakeReceiver.sync(context.applicationContext)
        onDispose(unregister)
    }

    fun loadApps(forceRefresh: Boolean) {
        scope.launch {
            if (forceRefresh) refreshing = true else initialLoading = apps.isEmpty()
            try {
                val loaded = withContext(Dispatchers.IO) {
                    runCatching { appsRepository.load(forceRefresh) }.getOrNull()
                }
                if (loaded != null) apps = loaded
            } finally {
                initialLoading = false
                refreshing = false
            }
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { loadApps(false) }
    LaunchedEffect(Unit) {
        if (apps.isEmpty()) {
            if (appsRepository.needsAppListPermission()) permissionLauncher.launch(APP_LIST_PERMISSION)
            else loadApps(false)
        }
    }

    val enabledPackages = remember(revision) { prefs.quickReplyPackages() }
    val filteredApps = remember(apps, query, revision) {
        val normalized = query.trim().lowercase()
        apps.asSequence()
            .filter {
                normalized.isEmpty() || it.appName.lowercase().contains(normalized) ||
                    it.packageName.lowercase().contains(normalized)
            }
            .sortedWith(
                compareByDescending<InstalledApp> {
                    it.packageName == QuickReplyPolicy.WECHAT ||
                        it.packageName in enabledPackages
                }.thenBy { it.appName.lowercase() },
            )
            .toList()
    }

    BarBlurHost {
        Box(modifier = Modifier.fillMaxSize()) {
            Scaffold(
                topBar = {
                    PageTopAppBar(
                        title = stringResource(R.string.ext_quick_reply),
                        largeTitle = stringResource(R.string.ext_quick_reply),
                        scrollBehavior = scrollBehavior,
                        navigationIcon = {
                            PageTopBarIconButton(onClick = onBack) {
                                Icon(MiuixIcons.Symbol.Back.imageVector, stringResource(R.string.back))
                            }
                        },
                        bottomContent = {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 12.dp, end = 12.dp, bottom = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                PageSearchField(
                                    label = stringResource(R.string.search_apps),
                                    query = query,
                                    onQueryChange = { query = it },
                                )
                            }
                        },
                    )
                },
            ) { padding ->
                BarBackdropContent(modifier = Modifier.fillMaxSize()) {
                    PullToRefresh(
                        isRefreshing = refreshing,
                        onRefresh = { loadApps(true) },
                        topAppBarScrollBehavior = scrollBehavior,
                        contentPadding = PaddingValues(top = padding.calculateTopPadding()),
                        modifier = Modifier.fillMaxSize(),
                        refreshTexts = listOf("", "", "", ""),
                    ) {
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(
                                start = 12.dp,
                                top = padding.calculateTopPadding(),
                                end = 12.dp,
                                bottom = 28.dp + LocalRootBottomBarPadding.current,
                            ),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            item {
                                SectionTitle(stringResource(R.string.quick_reply_risk_title))
                                AppCard(modifier = Modifier.fillMaxWidth()) {
                                    Text(
                                        text = stringResource(R.string.quick_reply_risk_summary),
                                        modifier = Modifier.padding(horizontal = 18.dp, vertical = 16.dp),
                                        fontSize = MiuixTheme.textStyles.body2.fontSize,
                                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                    )
                                }
                            }
                            item {
                                SectionTitle(stringResource(R.string.quick_reply_master_section))
                                AppCard(modifier = Modifier.fillMaxWidth()) {
                                    PreferenceSwitch(
                                        title = stringResource(R.string.quick_reply_master),
                                        summary = stringResource(R.string.quick_reply_master_summary),
                                        icon = MiuixIcons.Symbol.Settings.imageVector,
                                        checked = master,
                                        enabled = true,
                                    ) {
                                        masterState.value = it
                                        prefs.putBoolean(QuickReplyPolicy.KEY_ENABLED, it)
                                    }
                                    PreferenceSwitch(
                                        title = stringResource(R.string.quick_reply_wechat),
                                        summary = stringResource(R.string.quick_reply_wechat_summary),
                                        icon = MiuixIcons.Symbol.Settings.imageVector,
                                        checked = wechatState.value,
                                        enabled = master,
                                    ) {
                                        wechatState.value = it
                                        prefs.putBoolean(QuickReplyPolicy.KEY_WECHAT, it)
                                    }
                                }
                            }
                            item {
                                SectionTitle(stringResource(R.string.quick_reply_apps_section))
                            }
                            if (initialLoading) {
                                item {
                                    Box(
                                        modifier = Modifier.fillMaxWidth().padding(vertical = 64.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        CircularProgressIndicator()
                                    }
                                }
                            } else if (filteredApps.isEmpty()) {
                                item {
                                    Box(
                                        modifier = Modifier.fillMaxWidth().padding(vertical = 64.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            stringResource(
                                                if (query.isEmpty()) R.string.no_apps_found
                                                else R.string.no_matching_apps,
                                            ),
                                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                        )
                                    }
                                }
                            } else {
                                items(filteredApps, key = { it.packageName }) { app ->
                                    val icon by produceState<ImageBitmap?>(null, app.packageName) {
                                        value = withContext(Dispatchers.IO) {
                                            appsRepository.loadIcon(app.packageName)
                                        }
                                    }
                                    val excluded = QuickReplyPolicy.isHardExcluded(app.packageName)
                                    val isWechat = app.packageName == QuickReplyPolicy.WECHAT
                                    val checked = if (isWechat) wechatState.value
                                    else app.packageName in enabledPackages
                                    QuickReplyAppRow(
                                        app = app,
                                        icon = icon,
                                        checked = checked,
                                        // 硬性排除项永不可开启；微信由它自己的高风险开关控制。
                                        enabled = master && !excluded && !isWechat,
                                        excluded = excluded,
                                        onCheckedChange = { value ->
                                            prefs.setQuickReplyEnabled(app.packageName, value)
                                            revision++
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun QuickReplyAppRow(
    app: InstalledApp,
    icon: ImageBitmap?,
    checked: Boolean,
    enabled: Boolean,
    excluded: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val startAction: (@Composable () -> Unit)? = icon?.let { bitmap ->
        {
            Image(
                bitmap = bitmap,
                contentDescription = null,
                modifier = Modifier.padding(end = 14.dp).size(42.dp),
            )
        }
    }
    AppCard(modifier = Modifier.fillMaxWidth()) {
        BasicComponent(
            startAction = startAction,
            endActions = {
                // 灰显时把回调改成空操作：Miuix 的 Switch 不接受 enabled 参数，
                // 交互禁用由外层 BasicComponent(enabled=false) 负责。
                Switch(
                    checked = checked,
                    onCheckedChange = { if (enabled) onCheckedChange(it) },
                )
            },
            insideMargin = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            onClick = { if (enabled) onCheckedChange(!checked) },
            enabled = enabled,
            role = Role.Switch,
        ) {
            Text(
                text = app.appName,
                fontSize = MiuixTheme.textStyles.headline1.fontSize,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = if (enabled) MiuixTheme.colorScheme.onSurface
                else MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
            Text(
                text = app.packageName,
                fontSize = MiuixTheme.textStyles.footnote1.fontSize,
                fontWeight = FontWeight.Medium,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (excluded) {
                Text(
                    text = stringResource(R.string.quick_reply_hard_excluded),
                    fontSize = MiuixTheme.textStyles.footnote1.fontSize,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

private const val APP_LIST_PERMISSION = "com.android.permission.GET_INSTALLED_APPS"