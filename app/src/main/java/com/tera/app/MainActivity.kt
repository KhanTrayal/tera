package com.tera.app

import android.Manifest
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.tera.app.nearby.NearbyPermissionHelper
import com.tera.app.ui.components.MainTab
import com.tera.app.ui.components.TeraBottomNav
import com.tera.app.ui.screens.AddContactScreen
import com.tera.app.ui.screens.ChatScreen
import com.tera.app.ui.screens.HomeChatsScreen
import com.tera.app.ui.screens.IncomingNearbyRequestCard
import com.tera.app.ui.screens.NearbyRadarScreen
import com.tera.app.ui.screens.OnboardingScreen
import com.tera.app.ui.screens.PinLockScreen
import com.tera.app.ui.screens.ProfileSettingsScreen
import com.tera.app.ui.theme.TeraMotion
import com.tera.app.ui.theme.TeraPalette
import com.tera.app.ui.theme.TeraTheme
import com.tera.app.viewmodel.AppEntryState
import com.tera.app.viewmodel.AppViewModel
import dagger.hilt.android.AndroidEntryPoint

object Route {
    const val MAIN = "main"
    const val ADD_CONTACT = "add_contact/{initialTab}"
    const val CHAT = "chat/{peerPubkey}"

    fun addContact(initialTab: Int = 0) = "add_contact/$initialTab"
    fun chat(peerPubkey: String) = "chat/$peerPubkey"
}

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
        )
        setContent {
            TeraTheme {
                TeraRootHost(
                    onUpdateScreenShield = { secure ->
                        if (secure) {
                            window.setFlags(
                                WindowManager.LayoutParams.FLAG_SECURE,
                                WindowManager.LayoutParams.FLAG_SECURE
                            )
                        } else {
                            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                        }
                    }
                )
            }
        }
    }
}

@Composable
private fun TeraRootHost(
    onUpdateScreenShield: (Boolean) -> Unit,
    appVm: AppViewModel = hiltViewModel()
) {
    val entryState by appVm.entryState.collectAsState()
    val appLockEnabled by appVm.appLockEnabled.collectAsState()
    val lifecycleOwner = LocalLifecycleOwner.current
    val context = LocalContext.current
    var askedNotifPerm by rememberSaveable { mutableStateOf(false) }

    val notifPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { }

    // Auto-refresh hardware readiness (BT / Wi-Fi / Location / Permissions) whenever user returns from Settings!
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                appVm.onActivityResumed()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(appLockEnabled) {
        onUpdateScreenShield(appLockEnabled)
    }

    LaunchedEffect(entryState) {
        if (entryState == AppEntryState.READY &&
            !askedNotifPerm &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !NearbyPermissionHelper.hasNotificationPermission(context)
        ) {
            askedNotifPerm = true
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    when (entryState) {
        AppEntryState.LOADING -> Box(Modifier.fillMaxSize().background(TeraPalette.Ground))
        AppEntryState.ONBOARDING -> OnboardingScreen(onComplete = appVm::onOnboardingComplete)
        AppEntryState.LOCKED -> PinLockScreen(onVerifyPin = appVm::verifyAppPin)
        AppEntryState.READY -> TeraMainNavigation(appVm = appVm)
    }
}

/**
 * Low-overhead Navigation Host tuned for locked 60fps on entry-level GPUs (Helio G35 / PowerVR):
 *  - No SharedTransitionLayout Lookahead double-measurement wrapper
 *  - Bottom tabs are lazily composed once and kept alive (zero screen teardown/re-inflation jank!)
 *  - Pure GPU graphicsLayer alpha crossfade between tabs + crisp horizontal slide push routes
 */
@Composable
private fun TeraMainNavigation(appVm: AppViewModel) {
    val navController = rememberNavController()
    var activeTab by rememberSaveable { mutableStateOf(MainTab.CHATS) }
    val incomingRequests by appVm.incomingRequests.collectAsState()
    val totalUnreadCount by appVm.totalUnreadCount.collectAsState()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route

    // Lazily keep each visited bottom tab composed so switching tabs is instantaneous (0 inflation jank)
    var visitedNearby by rememberSaveable { mutableStateOf(false) }
    var visitedProfile by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(activeTab) {
        if (activeTab == MainTab.NEARBY) visitedNearby = true
        if (activeTab == MainTab.PROFILE) visitedProfile = true
    }

    val onNearbyTabNow = currentRoute == Route.MAIN && activeTab == MainTab.NEARBY
    val topOverlayRequest = if (!onNearbyTabNow) incomingRequests.firstOrNull() else null

    Box(Modifier.fillMaxSize()) {
        NavHost(
            navController = navController,
            startDestination = Route.MAIN,
            enterTransition = {
                slideInHorizontally(
                    animationSpec = tween(TeraMotion.DURATION_ROUTE_MS, easing = TeraMotion.EaseExpoOut)
                ) { it }
            },
            exitTransition = {
                slideOutHorizontally(
                    animationSpec = tween(TeraMotion.DURATION_ROUTE_MS, easing = TeraMotion.EaseExpoOut)
                ) { -(it * 0.14f).toInt() } + fadeOut(
                    animationSpec = tween(TeraMotion.DURATION_ROUTE_MS),
                    targetAlpha = 0.94f
                )
            },
            popEnterTransition = {
                slideInHorizontally(
                    animationSpec = tween(TeraMotion.DURATION_ROUTE_MS, easing = TeraMotion.EaseExpoOut)
                ) { -(it * 0.14f).toInt() } + fadeIn(
                    animationSpec = tween(TeraMotion.DURATION_ROUTE_MS),
                    initialAlpha = 0.94f
                )
            },
            popExitTransition = {
                slideOutHorizontally(
                    animationSpec = tween(TeraMotion.DURATION_ROUTE_MS, easing = TeraMotion.EaseExpoOut)
                ) { it }
            }
        ) {
            composable(Route.MAIN) {
                Column(Modifier.fillMaxSize().background(TeraPalette.Surface)) {
                    Box(Modifier.weight(1f)) {
                        TabSlot(isActive = activeTab == MainTab.CHATS) {
                            HomeChatsScreen(
                                onOpenChat = { pub -> navController.navigate(Route.chat(pub)) },
                                onAddContact = { navController.navigate(Route.addContact(0)) },
                                onGoToNearby = { activeTab = MainTab.NEARBY }
                            )
                        }
                        if (visitedNearby || activeTab == MainTab.NEARBY) {
                            TabSlot(isActive = activeTab == MainTab.NEARBY) {
                                NearbyRadarScreen(
                                    isActiveTab = activeTab == MainTab.NEARBY,
                                    onOpenChat = { pub -> navController.navigate(Route.chat(pub)) }
                                )
                            }
                        }
                        if (visitedProfile || activeTab == MainTab.PROFILE) {
                            TabSlot(isActive = activeTab == MainTab.PROFILE) {
                                ProfileSettingsScreen(
                                    onOpenMyCode = { navController.navigate(Route.addContact(0)) }
                                )
                            }
                        }
                    }

                    TeraBottomNav(
                        activeTab = activeTab,
                        onSelectTab = { activeTab = it },
                        hasUnreadChats = totalUnreadCount > 0,
                        hasNearbyRequest = incomingRequests.isNotEmpty()
                    )
                }
            }

            composable(
                route = Route.ADD_CONTACT,
                arguments = listOf(navArgument("initialTab") { type = NavType.IntType; defaultValue = 0 })
            ) { entry ->
                val initialTab = entry.arguments?.getInt("initialTab") ?: 0
                AddContactScreen(
                    initialTab = initialTab,
                    onBack = { navController.popBackStack() },
                    onContactAdded = { peerPub ->
                        navController.navigate(Route.chat(peerPub)) {
                            popUpTo(Route.MAIN)
                        }
                    },
                    onFindNearby = {
                        activeTab = MainTab.NEARBY
                        navController.popBackStack(Route.MAIN, inclusive = false)
                    }
                )
            }

            composable(
                route = Route.CHAT,
                arguments = listOf(navArgument("peerPubkey") { type = NavType.StringType })
            ) {
                ChatScreen(
                    onBack = { navController.popBackStack() }
                )
            }
        }

        // Global Cross-Screen Incoming Nearby Request Banner (visible on Chats, Profile, AddContact & ChatScreen!)
        AnimatedVisibility(
            visible = topOverlayRequest != null,
            enter = expandVertically(tween(220, easing = TeraMotion.EaseExpoOut)) + fadeIn(tween(180)),
            exit = shrinkVertically(tween(180, easing = TeraMotion.EaseExpoOut)) + fadeOut(tween(120)),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .zIndex(10f)
        ) {
            topOverlayRequest?.let { req ->
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 10.dp)
                ) {
                    IncomingNearbyRequestCard(
                        req = req,
                        onAccept = {
                            appVm.acceptNearbyRequest(req) { peerPub ->
                                navController.navigate(Route.chat(peerPub)) {
                                    launchSingleTop = true
                                }
                            }
                        },
                        onDecline = { appVm.declineNearbyRequest(req) }
                    )
                }
            }
        }
    }
}

/**
 * Pure GPU-layer tab container: keeps the tab's composition alive while fading alpha cleanly
 * with 0 recompositions during transition. Inactive tabs drop to zIndex 0 and alpha 0.
 */
@Composable
private fun TabSlot(
    isActive: Boolean,
    content: @Composable () -> Unit
) {
    val alphaState = animateFloatAsState(
        targetValue = if (isActive) 1f else 0f,
        animationSpec = tween(TeraMotion.DURATION_CROSSFADE_MS, easing = TeraMotion.EaseExpoOut),
        label = "tab_alpha"
    )
    Box(
        modifier = Modifier
            .fillMaxSize()
            .zIndex(if (isActive) 1f else 0f)
            .graphicsLayer {
                alpha = alphaState.value
                translationY = if (isActive) 0f else 6f
            }
    ) {
        content()
    }
}
