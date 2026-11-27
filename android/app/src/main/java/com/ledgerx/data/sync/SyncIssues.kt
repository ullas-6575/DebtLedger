package com.ledgerx.data.sync

import android.content.Context
import com.ledgerx.BuildConfig
import io.github.jan.supabase.exceptions.RestException
import io.github.jan.supabase.exceptions.HttpRequestException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.SerializationException
import java.io.IOException

internal class SyncSessionException : IllegalStateException()
internal class RecoveryUnavailableException : IllegalStateException()
internal fun requireRecoverySupport(action: String, supported: Boolean) {
    if (action in setOf("UNDO", "RESTORE") && !supported) throw RecoveryUnavailableException()
}

data class SyncProgress(val running: Boolean = false, val lastSuccessAt: Long? = null, val error: String? = null, val supportsRecovery: Boolean = false)

object SyncHealth {
    private val mutable = MutableStateFlow<Map<String, SyncProgress>>(emptyMap())
    val states = mutable.asStateFlow()
    fun update(owner: String, change: (SyncProgress) -> SyncProgress) {
        mutable.update { it + (owner to change(it[owner] ?: SyncProgress())) }
    }
    fun loadRecoverySupport(context: Context, owner: String) {
        val supported=context.getSharedPreferences("ledger_features",Context.MODE_PRIVATE)
            .getBoolean("${BuildConfig.SUPABASE_URL}:$owner",false)
        update(owner) { it.copy(supportsRecovery=supported) }
    }
    fun setRecoverySupport(context: Context, owner: String, supported: Boolean) {
        context.getSharedPreferences("ledger_features",Context.MODE_PRIVATE).edit()
            .putBoolean("${BuildConfig.SUPABASE_URL}:$owner",supported).apply()
        update(owner) { it.copy(supportsRecovery=supported) }
    }
}

/** Never display exception.message: SDK exceptions can contain request headers/tokens. */
fun syncIssue(error: Exception): String = when (error) {
    is RecoveryUnavailableException -> "Update the cloud database to enable recoverable Trash, then retry sync. Your records have not been removed."
    is SyncSessionException -> "Your sign-in session is unavailable. Connect and retry, or sign in again. Your local records are safe."
    is SerializationException -> "The cloud response could not be read. Update the app and check the database setup. Your local records are safe."
    is RestException -> serverSyncIssue(error.statusCode, error.error)
    is IOException, is HttpRequestException -> "Connection interrupted. Your changes are saved and will retry when connected."
    else -> "Sync could not finish. Your changes are saved; retry shortly."
}

fun serverSyncIssue(status: Int, error: String): String = when {
    error.contains("recovery period expired", true) -> "The 30-day recovery period has ended. This record can no longer be restored."
    error.contains("recovery Trash", true) -> "This record is no longer in recovery Trash. Sync to refresh the list."
    error.contains("cannot be restored", true) || error.contains("invalidate later repayments", true) ->
        "The loan or its repayments have changed. Review the latest records before restoring."
    error.contains("Undo later repayments", true) || error.contains("Undo repayments before", true) ->
        "Undo the repayments for this loan first, then retry this undo from Cloud sync."
    error.contains("Undo would leave", true) ->
        "Undo would leave insufficient funds. Undo dependent spending first, then retry from Cloud sync."
    error.contains("Repayment cannot be undone", true) ->
        "This repayment belongs to a loan that has changed. Refresh and review the current loan."
    error.contains("Repayment exceeds", true) || error.contains("Invalid amount", true) ->
        "This repayment exceeds the remaining loan balance. Reject this proposal and request the correct amount."
    error.contains("Correction below", true) -> "The corrected principal cannot be below repayments already confirmed."
    error.contains("Insufficient borrower", true) -> "The borrower has insufficient funds in the loan's repayment account."
    error.contains("Insufficient lender", true) -> "The lender has insufficient funds in the selected account."
    error.contains("Insufficient", true) -> "This change exceeds the available account balance. Review your latest transactions."
    error.contains("Invalid event decision", true) || error.contains("counterparty", true) ->
        "This proposal has changed or can only be decided by the other participant. Refresh the loan."
    error.contains("friendship", true) -> "An accepted friendship is required. Check the friend request first."
    error.contains("collision", true) -> "The server has different data for this record. Your local change has been kept for review."
    status == 401 -> "Your session needs refreshing. Reconnect, then sign in again if this continues."
    status == 403 -> "The server denied this change. Check account permissions before retrying."
    status == 404 -> "The ledger API is missing. Apply the project's database migrations, then retry."
    status == 429 -> "The server is busy. Sync will retry automatically."
    status >= 500 -> "The server is temporarily unavailable. Sync will retry automatically."
    else -> "The server rejected this change (HTTP $status). The record is saved locally for review."
}

fun isTransientSyncError(error: Exception) = error is IOException || error is HttpRequestException ||
    (error is RestException && (error.statusCode == 429 || error.statusCode >= 500 || error.statusCode == 401))
