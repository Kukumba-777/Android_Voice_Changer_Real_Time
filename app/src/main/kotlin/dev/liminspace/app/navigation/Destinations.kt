package dev.liminspace.app.navigation

import androidx.annotation.StringRes
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Article
import androidx.compose.material.icons.automirrored.rounded.Article
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.ui.graphics.vector.ImageVector
import dev.liminspace.app.R
import dev.liminspace.feature.converter.ConverterRoute
import dev.liminspace.feature.files.FilesRoute
import dev.liminspace.feature.home.HomeRoute
import dev.liminspace.feature.logs.LogsRoute
import dev.liminspace.feature.settings.SettingsRoute

/**
 * Top-level destinations shown in the bottom navigation bar.
 *
 * Adding a new tab is purely additive — register it here and wire its NavGraph
 * extension in [LiminSpaceRootScreen]; nothing else needs to know.
 */
enum class TopDestination(
    val route: String,
    @StringRes val labelRes: Int,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
) {
    HOME(
        route = HomeRoute.path,
        labelRes = R.string.nav_home,
        selectedIcon = Icons.Rounded.GraphicEq,
        unselectedIcon = Icons.Outlined.GraphicEq,
    ),
    FILES(
        route = FilesRoute.path,
        labelRes = R.string.nav_files,
        selectedIcon = Icons.Rounded.Folder,
        unselectedIcon = Icons.Outlined.Folder,
    ),
    CONVERTER(
        route = ConverterRoute.path,
        labelRes = R.string.nav_converter,
        selectedIcon = Icons.Rounded.AutoAwesome,
        unselectedIcon = Icons.Outlined.AutoAwesome,
    ),
    LOGS(
        route = LogsRoute.path,
        labelRes = R.string.nav_logs,
        selectedIcon = Icons.AutoMirrored.Rounded.Article,
        unselectedIcon = Icons.AutoMirrored.Outlined.Article,
    ),
    SETTINGS(
        route = SettingsRoute.path,
        labelRes = R.string.nav_settings,
        selectedIcon = Icons.Rounded.Settings,
        unselectedIcon = Icons.Outlined.Settings,
    );

    companion object {
        fun fromRoute(route: String?): TopDestination? =
            entries.firstOrNull { it.route == route }
    }
}
