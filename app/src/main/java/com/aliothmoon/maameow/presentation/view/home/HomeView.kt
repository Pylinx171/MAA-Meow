package com.aliothmoon.maameow.presentation.view.home

import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.key
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavController
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.datasource.ResourceDownloader
import com.aliothmoon.maameow.data.model.InfrastConfig
import com.aliothmoon.maameow.extension.assets.GachaAssetsStore
import com.aliothmoon.maameow.extension.assets.GachaAssetsSnapshot
import com.aliothmoon.maameow.extension.PylinxUiPolicy
import com.aliothmoon.maameow.extension.regular.InfrastTeamRepository
import com.aliothmoon.maameow.extension.regular.InfrastTeamSnapshot
import com.aliothmoon.maameow.extension.regular.belongsToProfile
import com.aliothmoon.maameow.extension.regular.RegularCountdownStore
import com.aliothmoon.maameow.presentation.components.AdaptiveTaskPromptDialog
import com.aliothmoon.maameow.presentation.components.ChangelogDialog
import com.aliothmoon.maameow.presentation.components.ReleaseNoteText
import com.aliothmoon.maameow.presentation.onboarding.onboardingBlocksStartupDialogs
import com.aliothmoon.maameow.presentation.state.UiEffect
import com.aliothmoon.maameow.presentation.viewmodel.HomeViewModel
import com.aliothmoon.maameow.presentation.viewmodel.RegularWeedingViewModel
import com.aliothmoon.maameow.presentation.viewmodel.UpdateViewModel
import com.aliothmoon.maameow.utils.i18n.asString
import com.aliothmoon.maameow.utils.i18n.resolve
import kotlinx.coroutines.delay
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject

/** 首页二级页签只响应点击，不参与主导航的横向滑动。 */
private enum class HomeSubTab { COUNTDOWN, ASSETS }

/**
 * 首页保留冷启动弹窗，以二级页签切换定期倒计时和资产统计。
 */
@Composable
@OptIn(ExperimentalMaterial3Api::class)
fun HomeView(
    navController: NavController,
    viewModel: HomeViewModel = koinViewModel(),
    updateViewModel: UpdateViewModel = koinViewModel(),
    countdownStore: RegularCountdownStore = koinInject(),
    teamRepository: InfrastTeamRepository = koinInject(),
    regularWeeding: RegularWeedingViewModel = koinInject(),
    depotRepository: com.aliothmoon.maameow.data.repository.DepotRepository = koinInject(),
    gachaAssetsStore: GachaAssetsStore = koinInject(),
) {
    HomeStartupEffectsAndDialogs(viewModel = viewModel, updateViewModel = updateViewModel)
    var selectedTab by rememberSaveable { mutableStateOf(HomeSubTab.COUNTDOWN) }

    Box(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {
            HomeTopBar()
            if (selectedTab == HomeSubTab.COUNTDOWN) {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    item {
                        HomeDashboardContent(countdownStore, teamRepository, regularWeeding, depotRepository)
                    }
                }
            } else {
                HomeAssetsContent(regularWeeding, depotRepository, gachaAssetsStore, Modifier.fillMaxWidth().weight(1f))
            }
            HomeSubTabs(selectedTab) { selectedTab = it }
        }
    }
}

/** 订阅与定期页一致的档案；切档销毁旧弹层，避免异步摘要写入另一档。 */
@Composable
private fun HomeAssetsContent(
    regularWeeding: RegularWeedingViewModel,
    depotRepository: com.aliothmoon.maameow.data.repository.DepotRepository,
    store: GachaAssetsStore,
    modifier: Modifier,
) {
    val profileId by regularWeeding.chainState.profileId.collectAsStateWithLifecycle()
    key(profileId) {
        val snap by remember(store, profileId) { store.snapshotsFor(profileId) }
            .collectAsStateWithLifecycle(initialValue = GachaAssetsSnapshot())
        val depotSnap by remember(depotRepository, profileId) { depotRepository.snapshotsFor(profileId) }
            .collectAsStateWithLifecycle(initialValue = com.aliothmoon.maameow.data.repository.DepotSnapshot())
        HomeAssetsTab(profileId, snap, depotSnap, store, modifier)
    }
}

/** 紧凑点击页签位于主导航正上方，不使用额外的横向手势容器。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HomeSubTabs(selectedTab: HomeSubTab, onSelect: (HomeSubTab) -> Unit) {
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
        HomeSubTab.entries.forEachIndexed { index, tab ->
            SegmentedButton(
                selected = selectedTab == tab, onClick = { onSelect(tab) },
                shape = SegmentedButtonDefaults.itemShape(index, HomeSubTab.entries.size),
            ) {
                Text(stringResource(if (tab == HomeSubTab.COUNTDOWN) R.string.home_tab_countdown else R.string.home_tab_assets))
            }
        }
    }
}

/** 订阅定期页所属档案；倒计时、队伍与仓库始终采用同一档案口径。 */
@Composable
private fun HomeDashboardContent(
    countdownStore: RegularCountdownStore,
    teamRepository: InfrastTeamRepository,
    regularWeeding: RegularWeedingViewModel,
    depotRepository: com.aliothmoon.maameow.data.repository.DepotRepository,
) {
    val allItems by countdownStore.items.collectAsStateWithLifecycle()
    val isPaused by countdownStore.isPaused.collectAsStateWithLifecycle()
    val allSnaps by teamRepository.allSnapshots.collectAsStateWithLifecycle()
    val regularChain by regularWeeding.chainState.chain.collectAsStateWithLifecycle()
    val regularProfileId by regularWeeding.chainState.profileId.collectAsStateWithLifecycle()
    val items = remember(allItems, regularProfileId) { allItems.filter { it.belongsToProfile(regularProfileId) } }
    val clientTypeFlow = remember(regularWeeding) { regularWeeding.chainState.clientTypeFlow }
    val regularClientType by clientTypeFlow.collectAsStateWithLifecycle(
        initialValue = regularWeeding.chainState.clientType)
    val infrastConfig = remember(regularChain) {
        regularChain.firstOrNull { it.config is InfrastConfig }?.config as? InfrastConfig
    }
    val depotSnap by remember(regularProfileId) { depotRepository.snapshotsFor(regularProfileId) }.collectAsStateWithLifecycle(
        initialValue = com.aliothmoon.maameow.data.repository.DepotSnapshot())
    val teamSnap = regularProfileId.let { allSnaps[it] } ?: InfrastTeamSnapshot()

    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val tickActive = infrastConfig?.regularDroneEnabled == true || items.isNotEmpty() || (teamSnap.fiammettaRecoverAtMs > nowMs)
    LaunchedEffect(tickActive) {
        while (tickActive) {
            nowMs = System.currentTimeMillis()
            delay(1_000L)
        }
    }

    HomeRegularDashboard(items, isPaused, infrastConfig, teamSnap, depotSnap, regularProfileId, regularClientType, nowMs)
}

/**
 * 首页顶部标题栏使用个人标题与装饰角标；总览订阅保持独立。
 */
@Composable
@OptIn(ExperimentalMaterial3Api::class)
private fun HomeTopBar() {
    TopAppBar(
        title = {
            Text(
                text = stringResource(R.string.home_app_title),
                fontWeight = FontWeight.SemiBold,
                style = MaterialTheme.typography.headlineMedium,
            )
        },
        actions = {
            Image(
                painter = painterResource(id = R.drawable.ic_home_title_badge),
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .padding(end = 12.dp)
                    .size(44.dp),
            )
        },
        colors = TopAppBarDefaults.topAppBarColors(
            containerColor = MaterialTheme.colorScheme.background,
            titleContentColor = MaterialTheme.colorScheme.onBackground,
            actionIconContentColor = MaterialTheme.colorScheme.primary,
        ),
    )
}

/** 首页启动弹窗保留通用公告及引导阻塞规则。 */
@Composable
private fun HomeStartupEffectsAndDialogs(
    viewModel: HomeViewModel,
    updateViewModel: UpdateViewModel,
) {
    val startupDialog by updateViewModel.startupUpdateDialog.collectAsStateWithLifecycle()
    val changelogDialog by updateViewModel.changelogDialog.collectAsStateWithLifecycle()
    val startupDialogsBlocked = onboardingBlocksStartupDialogs()
    HomeStartupEffects(viewModel, updateViewModel, startupDialogsBlocked)
    changelogDialog?.takeIf { !startupDialogsBlocked && !PylinxUiPolicy.HIDE_ANNOUNCEMENTS_AND_ONBOARDING }?.let {
        ChangelogDialog(content = it, onDismiss = { updateViewModel.dismissChangelog() })
    }
    startupDialog?.takeIf { !startupDialogsBlocked }?.let { result ->
        HomeStartupUpdateDialog(updateViewModel, result)
    }
}

/** 冷启动更新检查不受首页布局迁移影响。 */
@Composable
private fun HomeStartupEffects(
    viewModel: HomeViewModel,
    updateViewModel: UpdateViewModel,
    startupDialogsBlocked: Boolean,
) {
    val context = LocalContext.current

    LaunchedEffect(Unit) {
        updateViewModel.toastMessage.collect { Toast.makeText(context, it, Toast.LENGTH_SHORT).show() }
    }
    LaunchedEffect(viewModel) {
        viewModel.effects.collect { effect ->
            if (effect is UiEffect.Toast) {
                Toast.makeText(context, effect.message.resolve(context), if (effect.long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
            }
        }
    }
    // 资源无需解压，进首页即可刷新版本号并检查更新公告
    LaunchedEffect(Unit) {
        updateViewModel.refreshResourceVersion()
        if (!PylinxUiPolicy.HIDE_ANNOUNCEMENTS_AND_ONBOARDING) updateViewModel.checkPendingChangelog()
    }
    LaunchedEffect(startupDialogsBlocked) {
        if (!startupDialogsBlocked) updateViewModel.checkUpdatesOnStartup()
    }
}

/** 启动弹窗保留下载选择，关闭时可跳过当前安装版本的提醒。 */
@Composable
private fun HomeStartupUpdateDialog(
    updateViewModel: UpdateViewModel,
    result: com.aliothmoon.maameow.data.model.update.StartupUpdateResult,
) {
    var skipCurrentVersion by remember(result) { mutableStateOf(false) }
    val appVersionLine = result.appUpdate?.let { stringResource(R.string.dialog_update_app_version_line, it.version) }.orEmpty()
    val resourceMessage = result.resourceUpdate?.let {
        stringResource(R.string.update_confirm_message_resource, ResourceDownloader.formatVersionForDisplay(it.version))
    }.orEmpty()
    val releaseNote = result.appUpdate?.releaseNote
    AdaptiveTaskPromptDialog(
        visible = true,
        title = stringResource(R.string.dialog_update_found_title),
        icon = Icons.Rounded.Info,
        confirmText = stringResource(R.string.dialog_update_confirm),
        confirmColor = Color(0xFF4CAF50),
        dismissText = stringResource(R.string.dialog_update_dismiss),
        landscapeAdaptive = true,
        guardDismissFromAutoClick = true,
        onConfirm = {
            if (result.appUpdate != null) updateViewModel.confirmAppDownload(result.appUpdate.version)
            else updateViewModel.confirmResourceDownload()
            updateViewModel.dismissStartupDialog(skipCurrentVersion = false)
        },
        onDismissRequest = { updateViewModel.dismissStartupDialog(skipCurrentVersion = skipCurrentVersion) },
        content = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (!releaseNote.isNullOrBlank()) ReleaseNoteText(markdown = releaseNote, modifier = Modifier.fillMaxWidth())
                else Text(appVersionLine + resourceMessage, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                SkipCurrentVersionCheckboxRow(checked = skipCurrentVersion, onCheckedChange = { skipCurrentVersion = it })
            }
        },
    )
}

/** 整行作为复选框点击区域，避免内部复选框重复处理切换。 */
@Composable
private fun SkipCurrentVersionCheckboxRow(checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))
            .toggleable(value = checked, role = Role.Checkbox, onValueChange = onCheckedChange)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Checkbox(checked = checked, onCheckedChange = null)
        Text(
            stringResource(R.string.pylinx_update_skip_current_version),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}
