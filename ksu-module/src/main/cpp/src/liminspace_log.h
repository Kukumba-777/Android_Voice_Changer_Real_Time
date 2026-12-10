#pragma once
//
// Thin wrapper around android/log.h with a shared tag. Everything logged here
// flows into logcat as `[liminspacefx]`. The Kotlin LogSink in :core:common cannot
// see these messages — that's intentional, the in-app log buffer is for the
// app's own lifecycle, not for cross-process audio HAL spam.
//
namespace liminspace::log {
void v(const char* fmt, ...);
void d(const char* fmt, ...);
void i(const char* fmt, ...);
void w(const char* fmt, ...);
void e(const char* fmt, ...);
}  // namespace liminspace::log
