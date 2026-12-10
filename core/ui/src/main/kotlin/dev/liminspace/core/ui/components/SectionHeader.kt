package dev.liminspace.core.ui.components

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.liminspace.core.ui.LiminSpaceSpacing

@Composable
fun SectionHeader(
    title: String,
    modifier: Modifier = Modifier,
    padding: PaddingValues = PaddingValues(
        start = LiminSpaceSpacing.lg,
        end = LiminSpaceSpacing.lg,
        top = LiminSpaceSpacing.lg,
        bottom = LiminSpaceSpacing.sm,
    ),
) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = modifier.padding(padding),
    )
}
