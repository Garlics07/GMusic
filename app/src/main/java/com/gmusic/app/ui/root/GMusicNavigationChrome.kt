package com.gmusic.app.ui.root

import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.navigation.NavHostController
import com.gmusic.app.ui.player.MiniPlayerBar
import com.gmusic.app.ui.player.PlaybackProgressState
import com.gmusic.app.ui.player.PlayerUiState
import kotlinx.coroutines.flow.StateFlow

private val LandscapeRailItemShape = RoundedCornerShape(16.dp)

internal fun navigateToTopLevelTab(
    navController: NavHostController,
    destination: TopLevelDestination
) {
    val currentRoute = navController.currentBackStackEntry?.destination?.route
    if (currentRoute == destination.route) return
    if (destination != TopLevelDestination.HOME &&
        navController.popBackStack(destination.route, inclusive = false)
    ) {
        return
    }
    navController.navigate(destination.route) {
        popUpTo(navController.graph.startDestinationId) {
            saveState = true
        }
        launchSingleTop = true
        restoreState = true
    }
}

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
fun BoxScope.GMusicNavigationChrome(
    playerState: PlayerUiState,
    progressStateFlow: StateFlow<PlaybackProgressState>,
    currentRoute: String?,
    dockAlignment: Alignment,
    isLandscape: Boolean,
    contentStartPadding: Dp,
    contentEndPadding: Dp,
    onSelectDestination: (TopLevelDestination) -> Unit,
    onTogglePlayPause: () -> Unit,
    onToggleLike: () -> Unit,
    onSkipNext: () -> Unit,
    onSkipPrevious: () -> Unit,
    onDismissStop: () -> Unit,
    onOpenFullPlayer: () -> Unit,
    sharedTransitionScope: SharedTransitionScope,
    animatedVisibilityScope: AnimatedVisibilityScope
) {
    if (dockAlignment == Alignment.BottomCenter) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .background(Color.Transparent)
        ) {
            if (playerState.currentTrack != null) {
                MiniPlayerBar(
                    state = playerState,
                    progressStateFlow = progressStateFlow,
                    onTogglePlayPause = onTogglePlayPause,
                    onToggleLike = onToggleLike,
                    onSkipNext = onSkipNext,
                    onSkipPrevious = onSkipPrevious,
                    onDismissStop = onDismissStop,
                    onOpenFullPlayer = onOpenFullPlayer,
                    sharedTransitionScope = sharedTransitionScope,
                    animatedVisibilityScope = animatedVisibilityScope
                )
            }
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 6.dp)
                    .height(if (isLandscape) 56.dp else 62.dp),
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surfaceContainer,
                tonalElevation = 6.dp,
                shadowElevation = 8.dp
            ) {
                NavigationBar(
                    containerColor = Color.Transparent,
                    modifier = Modifier.fillMaxSize(),
                    windowInsets = WindowInsets(0, 0, 0, 0)
                ) {
                    TopLevelDestination.entries.forEach { destination ->
                        val selected = currentRoute == destination.route
                        NavigationBarItem(
                            selected = selected,
                            alwaysShowLabel = true,
                            onClick = { onSelectDestination(destination) },
                            icon = {
                                Icon(
                                    imageVector = if (selected) destination.selectedIcon else destination.unselectedIcon,
                                    contentDescription = stringResource(destination.labelRes),
                                    modifier = Modifier.size(22.dp)
                                )
                            },
                            label = {
                                Text(
                                    text = stringResource(destination.labelRes),
                                    style = MaterialTheme.typography.labelSmall
                                )
                            },
                            colors = NavigationBarItemDefaults.colors(
                                indicatorColor = MaterialTheme.colorScheme.primary,
                                selectedIconColor = Color.White,
                                selectedTextColor = Color.White,
                                unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        )
                    }
                }
            }
        }
    } else {
        // Landscape Dock ancorato al lato fisico inferiore del device
        if (playerState.currentTrack != null) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(
                        start = contentStartPadding,
                        end = contentEndPadding,
                        bottom = 8.dp
                    )
            ) {
                MiniPlayerBar(
                    state = playerState,
                    progressStateFlow = progressStateFlow,
                    onTogglePlayPause = onTogglePlayPause,
                    onToggleLike = onToggleLike,
                    onSkipNext = onSkipNext,
                    onSkipPrevious = onSkipPrevious,
                    onDismissStop = onDismissStop,
                    onOpenFullPlayer = onOpenFullPlayer,
                    sharedTransitionScope = sharedTransitionScope,
                    animatedVisibilityScope = animatedVisibilityScope
                )
            }
        }

        Surface(
            modifier = Modifier
                .align(dockAlignment)
                .padding(
                    start = if (dockAlignment == Alignment.CenterStart) 10.dp else 0.dp,
                    end = if (dockAlignment == Alignment.CenterEnd) 10.dp else 0.dp
                )
                .navigationBarsPadding()
                .displayCutoutPadding()
                .width(66.dp),
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainer,
            tonalElevation = 6.dp,
            shadowElevation = 8.dp
        ) {
            Column(
                modifier = Modifier.padding(vertical = 14.dp, horizontal = 4.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                TopLevelDestination.entries.forEach { destination ->
                    val selected = currentRoute == destination.route
                    Column(
                        modifier = Modifier
                            .clip(LandscapeRailItemShape)
                            .clickable { onSelectDestination(destination) }
                            .padding(horizontal = 4.dp, vertical = 6.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Box(
                            modifier = Modifier
                                .size(width = 46.dp, height = 30.dp)
                                .clip(CircleShape)
                                .background(
                                    if (selected) MaterialTheme.colorScheme.primary
                                    else Color.Transparent
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = if (selected) destination.selectedIcon else destination.unselectedIcon,
                                contentDescription = stringResource(destination.labelRes),
                                tint = if (selected) Color.White
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(22.dp)
                            )
                        }
                        Spacer(modifier = Modifier.height(3.dp))
                        Text(
                            text = stringResource(destination.labelRes),
                            style = MaterialTheme.typography.labelSmall,
                            color = if (selected) Color.White
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1
                        )
                    }
                }
            }
        }
    }
}
