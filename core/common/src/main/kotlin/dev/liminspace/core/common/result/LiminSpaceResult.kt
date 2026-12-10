package dev.liminspace.core.common.result

import android.content.Context
import androidx.annotation.StringRes
import dev.liminspace.core.common.R

/**
 * A discriminated result type used at module boundaries where Kotlin's built-in
 * [kotlin.Result] would obscure the failure mode (e.g. "module not installed"
 * vs "permission denied" vs "io error"). UI layers pattern-match on the sealed
 * cases to render the right state.
 */
sealed interface LiminSpaceResult<out T> {
    data class Success<T>(val value: T) : LiminSpaceResult<T>
    data class Failure(val error: LiminSpaceError) : LiminSpaceResult<Nothing>
}

data class UserMessage(@StringRes val resId: Int, val args: List<String> = emptyList()) {
    fun resolve(context: Context): String = context.getString(resId, *args.toTypedArray())
}

fun LiminSpaceError.userText(context: Context): String = userMessage.resolve(context)

sealed class LiminSpaceError(
    open val message: String,
    open val cause: Throwable? = null,
    open val userMessage: UserMessage = UserMessage(R.string.error_generic),
) {
    data class RootUnavailable(
        override val message: String = "Root is not available on this device",
    ) : LiminSpaceError(message, userMessage = UserMessage(R.string.error_root_unavailable))

    data class RootDenied(
        override val message: String = "Root access was denied",
    ) : LiminSpaceError(message, userMessage = UserMessage(R.string.error_root_denied))

    data class ModuleNotInstalled(
        override val message: String = "LiminSpace KSU module is not installed",
    ) : LiminSpaceError(message, userMessage = UserMessage(R.string.error_module_missing))

    data class ModuleVersionMismatch(val expected: String, val actual: String) :
        LiminSpaceError(
            "Module version mismatch: expected $expected, got $actual",
            userMessage = UserMessage(R.string.error_module_version),
        )

    data class Io(
        override val message: String,
        override val cause: Throwable? = null,
        override val userMessage: UserMessage = UserMessage(R.string.error_operation_failed),
    ) : LiminSpaceError(message, cause, userMessage)

    data class Unknown(
        override val message: String,
        override val cause: Throwable? = null,
        override val userMessage: UserMessage = UserMessage(R.string.error_generic),
    ) : LiminSpaceError(message, cause, userMessage)
}

inline fun <T, R> LiminSpaceResult<T>.map(transform: (T) -> R): LiminSpaceResult<R> = when (this) {
    is LiminSpaceResult.Success -> LiminSpaceResult.Success(transform(value))
    is LiminSpaceResult.Failure -> this
}

inline fun <T> LiminSpaceResult<T>.onSuccess(action: (T) -> Unit): LiminSpaceResult<T> = also {
    if (it is LiminSpaceResult.Success) action(it.value)
}

inline fun <T> LiminSpaceResult<T>.onFailure(action: (LiminSpaceError) -> Unit): LiminSpaceResult<T> = also {
    if (it is LiminSpaceResult.Failure) action(it.error)
}
