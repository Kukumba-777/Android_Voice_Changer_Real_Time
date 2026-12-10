package dev.liminspace.domain.log

import dev.liminspace.core.common.logging.LogEntry
import dev.liminspace.core.common.logging.LogLevel
import kotlinx.coroutines.flow.Flow

interface LogRepository {
    fun observeEntries(): Flow<List<LogEntry>>
    fun observeNew(): Flow<LogEntry>
    fun clear()
    fun filter(entries: List<LogEntry>, minLevel: LogLevel): List<LogEntry>
}
