package dev.liminspace.domain.media

import dev.liminspace.core.common.result.LiminSpaceResult
import java.io.InputStream
import java.io.OutputStream

interface UserBackup {
    suspend fun export(open: () -> OutputStream): LiminSpaceResult<Unit>
    suspend fun restore(open: () -> InputStream): LiminSpaceResult<Unit>
}
