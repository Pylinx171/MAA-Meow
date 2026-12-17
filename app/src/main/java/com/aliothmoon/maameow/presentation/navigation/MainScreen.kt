package com.aliothmoon.maameow.presentation.navigation

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavController
import com.aliothmoon.maameow.constant.Routes
import com.aliothmoon.maameow.presentation.LocalInputFocusManager
import com.aliothmoon.maameow.presentation.components.LocalPageVisible
import com.aliothmoon.maameow.presentation.components.ShizukuReadinessGate
import com.aliothmoon.maameow.presentation.components.consumeAllPointerEvents
import com.aliothmoon.maameow.presentation.components.rememberPageVisible
import com.aliothmoon.maameow.presentation.components.rememberStagedBeyondViewportCount
import com.aliothmoon.maameow.presentation.pip.LocalIsInPip
import com.aliothmoon.maameow.presentation.onboarding.onboardingBlocksStartupDialogs
import com.aliothmoon.maameow.presentation.view.background.BackgroundTaskView
import com.aliothmoon.maameow.presentation.view.home.HomeView
import com.aliothmoon.maameow.presentation.view.settings.SettingsView
import com.aliothmoon.maameow.presentation.viewmodel.BackgroundTaskViewModel
import com.aliothmoon.maameow.schedule.ui.ScheduleListView
import com.aliothmoon.maameow.theme.LocalReduceMotion
import com.aliothmoon.maameow.theme.MaaMotion
import com.aliothmoon.maameow.theme.PagerPageSpacing
import com.aliothmoon.maameow.theme.rememberMaaPagerFling
import com.aliothmoon.maameow.theme.rememberOuterPagerNestedScroll
import kotlinx.coroutines.launch
import org.koin.compose.koinInject
import kotlin.math.abs


/** 承载主导航；定期活跃时禁用普通定时，始终保留设置入口。 */
@Composable
fun MainScreen(
    modifier: Modifier = Modifier,
    navController: NavController,
    backgroundTaskViewModel: BackgroundTaskViewModel,
    onViewAnnouncement: () -> Unit = {},
    onViewOnboarding: () -> Unit = {},
    onTabChanged: (route: String) -> Unit = {},
    visible: Boolean = true,
    fullscreen: Boolean = false,
    parallax: MutableFloatState,
) {
    val pagerState = rememberPagerState(pageCount = { BottomNavTab.all.size })
    val chromeHidden = fullscreen || LocalIsInPip.current
    val mainVisible = rememberUpdatedState(visible)
    val goToPage = mainPageNavigation(pagerState, visible, chromeHidden)
    MainPageEffects(pagerState, parallax, onTabChanged)
    val countdownStore: com.aliothmoon.maameow.extension.regular.RegularCountdownStore = koinInject()
    val scheduleLocked by countdownStore.hasActiveCountdowns.collectAsStateWithLifecycle()
    MainTabRequests(navController, backgroundTaskViewModel, pagerState, scheduleLocked, goToPage)
    MainScreenScaffold(modifier, visible, chromeHidden, pagerState, scheduleLocked, goToPage) {
        MainScreenPager(pagerState, mainVisible, visible && !chromeHidden) { page ->
            MainPageContent(page, navController, backgroundTaskViewModel, pagerState,
                mainVisible, scheduleLocked, onViewAnnouncement, onViewOnboarding)
        }
    }
    if (visible && !LocalIsInPip.current && !onboardingBlocksStartupDialogs()) ShizukuReadinessGate()
}

/** 页面回调取最新闭包；分页位置持续上报，减弱动效由背景层处理。 */
@Composable
private fun MainPageEffects(pagerState: PagerState, parallax: MutableFloatState, onTabChanged: (String) -> Unit) {
    val tabChanged by rememberUpdatedState(onTabChanged)
    LaunchedEffect(pagerState) {
        snapshotFlow { BottomNavTab.all[pagerState.currentPage].route }.collect { tabChanged(it) }
    }
    LaunchedEffect(pagerState) {
        val lastIndex = (BottomNavTab.all.size - 1).coerceAtLeast(1)
        // 用连续位置防止越过中点时视差翻转。
        snapshotFlow { pagerState.currentPage + pagerState.currentPageOffsetFraction }
            .collect { position -> parallax.floatValue = (position / lastIndex * 2f - 1f).coerceIn(-1f, 1f) }
    }
}

/** 切页先清输入焦点；MutatorMutex 让后一次导航接管动画。 */
@Composable
private fun mainPageNavigation(pagerState: PagerState, visible: Boolean, chromeHidden: Boolean): (Int, Boolean) -> Unit {
    val scope = rememberCoroutineScope()
    val reduceMotion = LocalReduceMotion.current
    val inputFocus = LocalInputFocusManager.current
    val goToPage: (Int, Boolean) -> Unit = { index, animate ->
        if (index in BottomNavTab.all.indices && index != pagerState.targetPage) {
            inputFocus.clear()
            scope.launch {
                if (!animate) pagerState.scrollToPage(index)
                else {
                    val distance = abs(index - pagerState.currentPage).coerceAtLeast(1)
                    pagerState.animateScrollToPage(index, animationSpec = tween(
                        durationMillis = MaaMotion.pagerDuration(distance, reduceMotion), easing = MaaMotion.Emphasized))
                }
            }
        }
    }
    // 全屏返回由后台任务页处理，其他非首页 Tab 返回首页。
    BackHandler(enabled = visible && !chromeHidden && pagerState.targetPage != 0) { goToPage(0, true) }
    return goToPage
}

/** 保留定期任务浮出后台页与定时页互斥的既有语义。 */
@Composable
private fun MainTabRequests(
    navController: NavController, viewModel: BackgroundTaskViewModel, pagerState: PagerState,
    scheduleLocked: Boolean, goToPage: (Int, Boolean) -> Unit,
) {
    fun surfaceToTab(tab: BottomNavTab, animate: Boolean = true) {
        // 主 Tab 路由为空占位，只能先弹回主界面再切分页。
        navController.popBackStack(Routes.HOME, false)
        goToPage(BottomNavTab.all.indexOf(tab), animate)
    }
    val pendingNavigateRequestId by viewModel.pendingNavigateRequestId.collectAsStateWithLifecycle()
    LaunchedEffect(pendingNavigateRequestId) {
        if (pendingNavigateRequestId != null) {
            surfaceToTab(BottomNavTab.BACKGROUND)
            viewModel.onNavigateForScheduledLaunch()
        }
    }
    val mainTabNavigator: MainTabNavigator = koinInject()
    val mainTabRequest by mainTabNavigator.request.collectAsStateWithLifecycle()
    LaunchedEffect(mainTabRequest) {
        mainTabRequest?.let { request ->
            if (!(scheduleLocked && request.tab == BottomNavTab.SCHEDULE)) surfaceToTab(request.tab, request.animate)
            mainTabNavigator.consume()
        }
    }
    LaunchedEffect(scheduleLocked, pagerState.settledPage) {
        if (scheduleLocked && BottomNavTab.all[pagerState.settledPage] == BottomNavTab.SCHEDULE)
            goToPage(BottomNavTab.all.indexOf(BottomNavTab.BACKGROUND), false)
    }
}

/** 隐藏时保留分页组合树但禁止绘制与触摸穿透，避免状态丢失。 */
@Composable
private fun MainScreenScaffold(
    modifier: Modifier, visible: Boolean, chromeHidden: Boolean, pagerState: PagerState,
    scheduleLocked: Boolean, goToPage: (Int, Boolean) -> Unit, content: @Composable () -> Unit,
) {
    Scaffold(modifier = modifier, bottomBar = {
        if (visible && !chromeHidden) AppBottomNavigation(
            currentRoute = BottomNavTab.all[pagerState.targetPage].route,
            onTabSelected = { tab ->
                if (!(scheduleLocked && tab == BottomNavTab.SCHEDULE)) goToPage(BottomNavTab.all.indexOf(tab), true)
            },
            disabledTabs = if (scheduleLocked) setOf(BottomNavTab.SCHEDULE) else emptySet(),
        )
    }) { paddingValues ->
        Box(Modifier.fillMaxSize().padding(bottom = paddingValues.calculateBottomPadding())
            .graphicsLayer { alpha = if (visible) 1f else 0f }) {
            content()
            if (!visible) Box(Modifier.matchParentSize().consumeAllPointerEvents())
        }
    }
}

/** 离屏页隔离焦点搜索，页内可见性仍沿用同一个 State。 */
@Composable
private fun MainScreenPager(
    pagerState: PagerState, mainVisible: State<Boolean>, userScrollEnabled: Boolean,
    content: @Composable (Int) -> Unit,
) {
    val pagerFling = rememberMaaPagerFling(pagerState)
    CompositionLocalProvider(LocalPageVisible provides mainVisible) {
        HorizontalPager(
            state = pagerState,
            beyondViewportPageCount = rememberStagedBeyondViewportCount(pagerState, BottomNavTab.all.lastIndex),
            modifier = Modifier.fillMaxSize(), key = { BottomNavTab.all[it].route },
            userScrollEnabled = userScrollEnabled, pageSpacing = PagerPageSpacing, flingBehavior = pagerFling,
            pageNestedScrollConnection = rememberOuterPagerNestedScroll(pagerState, pagerFling),
        ) { page ->
            val pageVisible = rememberPageVisible(pagerState, page)
            CompositionLocalProvider(LocalPageVisible provides pageVisible) {
                Box(Modifier.fillMaxSize().focusProperties { canFocus = pageVisible.value }) { content(page) }
            }
        }
    }
}

/** 各页面保持原导航与定时锁覆盖，焦点围栏由外层分页容器统一提供。 */
@Composable
private fun MainPageContent(
    page: Int, navController: NavController, viewModel: BackgroundTaskViewModel, pagerState: PagerState,
    mainVisible: State<Boolean>, scheduleLocked: Boolean, onViewAnnouncement: () -> Unit, onViewOnboarding: () -> Unit,
) {
    when (BottomNavTab.all[page]) {
        BottomNavTab.HOME -> HomeView(navController = navController)
        BottomNavTab.BACKGROUND -> BackgroundTaskView(viewModel = viewModel,
            isActivePage = { mainVisible.value && pagerState.targetPage == page })
        BottomNavTab.SCHEDULE -> Box(Modifier.fillMaxSize()) {
            ScheduleListView(navController = navController, isActivePage = {
                !scheduleLocked && mainVisible.value && !pagerState.isScrollInProgress && pagerState.settledPage == page
            })
            com.aliothmoon.maameow.presentation.view.panel.RegularScheduleLockOverlay(locked = scheduleLocked)
        }
        BottomNavTab.SETTINGS -> SettingsView(navController = navController,
            onViewAnnouncement = onViewAnnouncement, onViewOnboarding = onViewOnboarding)
    }
}
