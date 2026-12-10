package dev.liminspace.feature.converter

import androidx.navigation.NavGraphBuilder
import androidx.navigation.compose.composable

object ConverterRoute {
    const val path = "converter"
    const val videoPath = "converter/video"
}

fun NavGraphBuilder.converterGraph(onOpenAvatarModels: () -> Unit) {
    composable(ConverterRoute.path) {
        ConverterScreen(onOpenAvatarModels = onOpenAvatarModels)
    }
    composable(ConverterRoute.videoPath) {
        ConverterScreen(onOpenAvatarModels = onOpenAvatarModels, startOnVideo = true)
    }
}
