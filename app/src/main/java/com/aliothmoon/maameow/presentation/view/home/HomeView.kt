package com.aliothmoon.maameow.presentation.view.home

import android.widget.Toast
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavController
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.data.datasource.ResourceDownloader
import com.aliothmoon.maameow.data.model.InfrastConfig
import com.aliothmoon.maameow.domain.state.ResourceInitState
import com.aliothmoon.maameow.extension.PylinxUiPolicy
import com.aliothmoon.maameow.extension.regular.InfrastTeamRepository
import com.aliothmoon.maameow.extension.regular.InfrastTeamSnapshot
import com.aliothmoon.maameow.extension.regular.belongsToProfile
import com.aliothmoon.maameow.extension.regular.RegularCountdownStore
import com.aliothmoon.maameow.presentation.components.AdaptiveTaskPromptDialog
import com.aliothmoon.maameow.presentation.components.ChangelogDialog
import com.aliothmoon.maameow.presentation.components.ReleaseNoteText
import com.aliothmoon.maameow.presentation.components.ResourceInitDialog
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

/**
 * 首页：保留冷启动资源初始化、更新检查与弹窗，页面主体展示定期除草倒计时总览。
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
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    HomeStartupEffectsAndDialogs(viewModel = viewModel, updateViewModel = updateViewModel, uiState = uiState)

    Box(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {
            HomeTopBar()
            LazyColumn(
                modifier = Modifier.fillMaxSize().weight(1f),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item {
                    HomeDashboardContent(countdownStore, teamRepository, regularWeeding, depotRepository)
                }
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
    uiState: com.aliothmoon.maameow.presentation.state.HomeUiState,
) {
    val startupDialog by updateViewModel.startupUpdateDialog.collectAsStateWithLifecycle()
    val changelogDialog by updateViewModel.changelogDialog.collectAsStateWithLifecycle()
    val showCoreDirInaccessibleDialog by viewModel.showCoreDirInaccessibleDialog.collectAsStateWithLifecycle()
    val startupDialogsBlocked = onboardingBlocksStartupDialogs()
    HomeStartupEffects(viewModel, updateViewModel, uiState, startupDialogsBlocked)
    var failedDialogDismissed by remember(uiState.resourceInitState) { mutableStateOf(false) }
    if (uiState.resourceInitState !is ResourceInitState.Failed || !failedDialogDismissed) {
        ResourceInitDialog(uiState.resourceInitState, { failedDialogDismissed = true }, { viewModel.onTryResourceInit() })
    }
    changelogDialog?.takeIf { !startupDialogsBlocked && !PylinxUiPolicy.HIDE_ANNOUNCEMENTS_AND_ONBOARDING }?.let {
        ChangelogDialog(content = it, onDismiss = { updateViewModel.dismissChangelog() })
    }
    startupDialog?.takeIf { !startupDialogsBlocked }?.let { result ->
        HomeStartupUpdateDialog(updateViewModel, result)
    }
    HomeStartupAlertDialogs(viewModel, showCoreDirInaccessibleDialog)
}

/** 冷启动资源与更新检查不受首页布局迁移影响。 */
@Composable
private fun HomeStartupEffects(
    viewModel: HomeViewModel, updateViewModel: UpdateViewModel,
    uiState: com.aliothmoon.maameow.presentation.state.HomeUiState,
    startupDialogsBlocked: Boolean,
) {
    val context = LocalContext.current

    LaunchedEffect(Unit) { viewModel.checkAndInitResource() }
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
    LaunchedEffect(uiState.resourceInitState) {
        if (uiState.resourceInitState is ResourceInitState.Ready) {
            updateViewModel.refreshResourceVersion()
            if (!PylinxUiPolicy.HIDE_ANNOUNCEMENTS_AND_ONBOARDING) updateViewModel.checkPendingChangelog()
        }
    }
    LaunchedEffect(uiState.resourceInitState, startupDialogsBlocked) {
        if (uiState.resourceInitState is ResourceInitState.Ready && !startupDialogsBlocked) updateViewModel.checkUpdatesOnStartup()
    }

}

/** 首页保留资源目录异常提示；运行模式异常由设置页设备区唯一承载。 */
@Composable
private fun HomeStartupAlertDialogs(
    viewModel: HomeViewModel,
    showCoreDirInaccessibleDialog: Boolean,
) {
    if (showCoreDirInaccessibleDialog) {
        AdaptiveTaskPromptDialog(
            visible = true,
            title = stringResource(R.string.dialog_core_dir_inaccessible_title),
            message = stringResource(if (viewModel.isCoreSeparated) R.string.dialog_core_dir_local_tmp_inaccessible_message else R.string.dialog_core_dir_inaccessible_message),
            icon = Icons.Rounded.Warning,
            confirmText = stringResource(R.string.dialog_core_data_location_switch_confirm),
            dismissText = stringResource(R.string.common_cancel),
            onConfirm = { viewModel.switchCoreDataLocationForAccess() },
            onDismissRequest = { viewModel.dismissCoreDirInaccessibleDialog() },
        )
    }

}

/** 确认弹窗沿用原有下载选择与关闭语义，不切换更新源。 */
@Composable
private fun HomeStartupUpdateDialog(
    updateViewModel: UpdateViewModel,
    result: com.aliothmoon.maameow.data.model.update.StartupUpdateResult,
) {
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
            updateViewModel.dismissStartupDialog()
        },
        onDismissRequest = { updateViewModel.dismissStartupDialog() },
        content = {
            if (!releaseNote.isNullOrBlank()) ReleaseNoteText(markdown = releaseNote, modifier = Modifier.fillMaxWidth())
            else Text(appVersionLine + resourceMessage, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        },
    )
}
