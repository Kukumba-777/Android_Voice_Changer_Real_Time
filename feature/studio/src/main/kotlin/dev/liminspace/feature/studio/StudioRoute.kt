package dev.liminspace.feature.studio

import androidx.navigation.NavController
import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable

object AvatarModelsRoute {
    const val path = "studio/avatars"
}

object ConfigsRoute {
    const val path = "studio/configs"
}

object FaceEffectsRoute {
    const val path = "studio/face-effects"
}

fun NavGraphBuilder.studioGraph(navController: NavController) {
    composable(AvatarModelsRoute.path) {
        StudioAvatarScreen(
            onBack = { navController.popBackStack() },
        )
    }
    composable(ConfigsRoute.path) {
        StudioPlaceholderScreen(
            kind = StudioKind.CONFIGS,
            onBack = { navController.popBackStack() },
        )
    }
    composable(FaceEffectsRoute.path) {
        FaceEffectsScreen(onBack = { navController.popBackStack() })
    }
}
