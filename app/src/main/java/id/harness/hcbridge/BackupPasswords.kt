package id.harness.hcbridge

import androidx.lifecycle.ViewModel
import androidx.lifecycle.MutableLiveData
import android.content.Context
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Memory only: survives rotation while SAF is open, never saved in a Bundle or on disk. */
internal class BackupPasswords : ViewModel() {
    private var pendingExport: CharArray? = null
    private var pendingImport: CharArray? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val busy = MutableLiveData(false)
    val result = MutableLiveData<Result?>(null)

    data class Result(val exporting: Boolean, val locale: String? = null,
        val error: Throwable? = null, val expired: Boolean = false)

    fun put(forExport: Boolean, password: CharArray): Boolean {
        if (busy.value == true) { password.fill('\u0000'); return false }
        take(forExport)?.fill('\u0000')
        if (forExport) pendingExport = password else pendingImport = password
        return true
    }

    fun cancel(forExport: Boolean) { take(forExport)?.fill('\u0000') }

    /** Application context only; the current Activity consumes completion after rotation. */
    fun start(context: Context, forExport: Boolean, uri: Uri, locale: String = ""): Boolean {
        if (busy.value == true) return false
        val password = take(forExport)
        if (password == null) {
            result.value = Result(forExport, expired = true)
            return false
        }
        val app = context.applicationContext
        busy.value = true
        scope.launch {
            val outcome = try {
                val restoredLocale = withContext(Dispatchers.IO) {
                    if (forExport) { Backup.exportTo(app, uri, password, locale); null }
                    else Backup.importFrom(app, uri, password)
                }
                Result(forExport, locale = restoredLocale)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Result(forExport, error = error)
            } finally {
                password.fill('\u0000')
            }
            busy.value = false
            result.value = outcome
        }
        return true
    }

    fun consumeResult(): Result? {
        val completed = result.value ?: return null
        result.value = null
        return completed
    }

    /** Ownership moves to the result callback, which must wipe even cancelled requests. */
    fun take(forExport: Boolean): CharArray? = if (forExport) {
        pendingExport.also { pendingExport = null }
    } else {
        pendingImport.also { pendingImport = null }
    }

    override fun onCleared() {
        take(true)?.fill('\u0000')
        take(false)?.fill('\u0000')
        scope.cancel()
    }
}
