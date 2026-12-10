package dev.liminspace.app.navigation

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import dev.liminspace.feature.converter.ConverterRoute
import dev.liminspace.feature.converter.converterGraph
import dev.liminspace.feature.files.filesGraph
import dev.liminspace.feature.home.homeGraph
import dev.liminspace.feature.logs.logsGraph
import dev.liminspace.feature.presets.PresetsRoute
import dev.liminspace.feature.presets.presetsGraph
import dev.liminspace.feature.settings.settingsGraph
import dev.liminspace.feature.studio.AvatarModelsRoute
import dev.liminspace.feature.studio.ConfigsRoute
import dev.liminspace.feature.studio.FaceEffectsRoute
import dev.liminspace.feature.studio.studioGraph

@Composable
fun LiminSpaceRootScreen() {
    val navController = rememberNavController()

    Scaffold(
        bottomBar = {
            val backStackEntry by navController.currentBackStackEntryAsState()
            val currentRoute = backStackEntry?.destination?.route
            val currentTop = TopDestination.fromRoute(currentRoute)
            val compact = LocalConfiguration.current.screenWidthDp < 420

            if (currentTop != null) NavigationBar {
                TopDestination.entries.forEach { destination ->
                    val selected = destination == currentTop
                    NavigationBarItem(
                        selected = selected,
                        alwaysShowLabel = !compact,
                        icon = {
                            Icon(
                                imageVector = if (selected) destination.selectedIcon else destination.unselectedIcon,
                                contentDescription = if (selected || !compact) null else stringResource(destination.labelRes),
                            )
                        },
                        label = {
                            Text(stringResource(destination.labelRes), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        },
                        onClick = {
                            navController.navigate(destination.route) {
                                popUpTo(navController.graph.findStartDestination().id) {
                                    saveState = true
                                }
                                launchSingleTop = true
                                restoreState = true
                            }
                        },
                    )
                }
            }
        },
    ) { innerPadding ->
        NavHost(
            navController = navController,
            startDestination = TopDestination.HOME.route,
            modifier = Modifier.padding(innerPadding),
        ) {
            // Every feature module contributes its own subgraph extension.
            // Adding a feature = one new call site here + entry in TopDestination.
            homeGraph(
                onOpenPresets = { navController.navigate(PresetsRoute.path) },
                onOpenAvatarModels = { navController.navigate(AvatarModelsRoute.path) },
                onOpenConfigs = { navController.navigate(ConfigsRoute.path) },
                onOpenVirtualCamera = { navController.navigate(ConverterRoute.videoPath) },
                onOpenFaceEffects = { navController.navigate(FaceEffectsRoute.path) },
            )
            presetsGraph(navController)
            converterGraph(onOpenAvatarModels = { navController.navigate(AvatarModelsRoute.path) })
            filesGraph()
            settingsGraph(navController)
            logsGraph(navController)
            studioGraph(navController)
        }
    }
}
