package dev.liminspace.feature.home

import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable

object HomeRoute {
    const val path = "home"
}

fun NavGraphBuilder.homeGraph(
    onOpenPresets: () -> Unit,
    onOpenAvatarModels: () -> Unit,
    onOpenConfigs: () -> Unit,
    onOpenVirtualCamera: () -> Unit,
    onOpenFaceEffects: () -> Unit,
) {
    composable(HomeRoute.path) {
        HomeScreen(
            onOpenPresets = onOpenPresets,
            onOpenAvatarModels = onOpenAvatarModels,
            onOpenConfigs = onOpenConfigs,
            onOpenVirtualCamera = onOpenVirtualCamera,
            onOpenFaceEffects = onOpenFaceEffects,
        )
    }
}
