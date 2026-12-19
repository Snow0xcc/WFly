// WFly 设置根：主界面 Pager 始终组合 + 悬浮底栏 + 分类下钻覆盖层（对齐 wcx MainPagerScreen + MiuixStackNavigator）

package io.github.wfly.loader.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 设置主界面。主界面 Pager 始终组合在下层（下钻时视差偏移 + 暗化），
 * 分类下钻作为覆盖层从右侧滑入（squircle 圆角 + 阴影）。
 */
@Composable
fun WFlySettingsRoot(
    onExitRoot: () -> Unit,
    onDarkChange: (Boolean) -> Unit = {},
    initialTab: MainTab = MainTab.Home
) {
    val stack = remember { mutableStateListOf<NavTarget>() }
    var featuresQuery by remember { mutableStateOf("") }
    var lastStackPopTime by remember { mutableStateOf(0L) }

    // 返回分发：逐级消费；根页面直接退出（onExitRoot 内部用 exiting AtomicBoolean 防重复 dismiss）。
    // 注意：此处不再叠加 800ms 防抖——外层 dispatchBackSafe 已有 400ms 防抖，
    // 双层防抖会导致连续按返回时根页退出被吞，表现为"模块页无法返回微信、只能切后台"。
    BackHandler(enabled = true) {
        when {
            stack.isNotEmpty() -> {
                lastStackPopTime = android.os.SystemClock.uptimeMillis()
                stack.removeAt(stack.lastIndex)
            }
            featuresQuery.isNotBlank() -> {
                featuresQuery = ""
            }
            else -> onExitRoot()
        }
    }

    val pagerState = rememberPagerState(
        initialPage = initialTab.ordinal.coerceIn(0, MainTab.entries.lastIndex),
        pageCount = { MainTab.entries.size }
    )
    val scope = rememberCoroutineScope()
    val currentTab by remember {
        derivedStateOf {
            MainTab.entries[pagerState.currentPage.coerceIn(0, MainTab.entries.lastIndex)]
        }
    }
    val positionProgress by remember {
        derivedStateOf {
            pagerState.currentPage + pagerState.currentPageOffsetFraction
        }
    }

    // 主界面内容（Pager + 底栏）——始终组合
    val mainContent: @Composable () -> Unit = {
        Box(
            Modifier
                .fillMaxSize()
                .background(MiuixTheme.colorScheme.background)
        ) {
            HorizontalPager(
                state = pagerState,
                modifier = Modifier.fillMaxSize(),
                // 只组合当前页：首屏组合成本直接决定「打开设置页是否像卡死」，
                // 相邻页（首页含设备信息/统计）留到滑动时再组合。
                beyondViewportPageCount = 0,
                userScrollEnabled = true
            ) { pageIdx ->
                when (MainTab.entries.getOrNull(pageIdx) ?: MainTab.Home) {
                    MainTab.Home -> HomePager(onClose = onExitRoot)
                    MainTab.Features -> FeaturesPager(
                        query = featuresQuery,
                        onQueryChange = { featuresQuery = it },
                        onOpenCategory = { stack.add(NavTarget.Category(it)) },
                        onClose = onExitRoot
                    )
                    MainTab.Logs -> LogsPager(onClose = onExitRoot)
                    MainTab.Settings -> SettingsPager(onDarkChange = onDarkChange, onClose = onExitRoot)
                }
            }

            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(bottom = 12.dp)
                    .zIndex(1f)
            ) {
                FloatingBottomBar(
                    current = currentTab,
                    positionProgress = positionProgress,
                    onSelect = { tab ->
                        scope.launch {
                            runCatching { pagerState.animateScrollToPage(tab.ordinal) }
                        }
                    }
                )
            }
        }
    }

    MiuixStackNavigator(
        stack = stack.toList(),
        pop = {
            if (stack.isNotEmpty()) stack.removeAt(stack.lastIndex)
        },
        background = mainContent,
        content = { target ->
            when (target) {
                is NavTarget.Category -> CategoryDetailScreen(
                    category = target.category,
                    onBack = {
                        if (stack.isNotEmpty()) stack.removeAt(stack.lastIndex)
                    }
                )
            }
        }
    )
}
