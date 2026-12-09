package com.lab.ringcollect.viewmodel

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.PersistableBundle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lab.ringcollect.core.model.repo.ParticipantRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.Base64
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** Reads a key only after the confirmation click; no key enters UI state or saved state. */
@HiltViewModel
class KeyBackupViewModel @Inject constructor(
    private val participants: ParticipantRepository,
    @ApplicationContext context: Context,
) : ViewModel() {
    private val clipboard = context.getSystemService(ClipboardManager::class.java)
    private var clipLabel: String? = null
    private var copiedOwner: Long? = null
    private var expiry: Job? = null
    init {
        viewModelScope.launch {
            participants.participant.collect { current ->
                if (copiedOwner != null && (current == null || current.enrollmentId != copiedOwner || current.consentAtUtcMs <= 0)) clearOwnCopy()
            }
        }
    }
    suspend fun copyConfirmed(owner: Long): Boolean {
        val bytes = try { participants.researchKeyForBackup(owner) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { null } ?: return false
        return try {
            val current = participants.participant.first()
            if (bytes.size != 32 || current?.enrollmentId != owner || current.consentAtUtcMs <= 0) return false
            currentCoroutineContext().ensureActive()
            val label = "入组解密密钥-" + UUID.randomUUID()
            val clip = ClipData.newPlainText(label, Base64.getUrlEncoder().withoutPadding().encodeToString(bytes))
            clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
            clipboard.setPrimaryClip(clip)
            clipLabel = label
            copiedOwner = owner
            expiry?.cancel()
            expiry = viewModelScope.launch { delay(60_000); clearOwnCopy() }
            true
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { false }
        finally { bytes.fill(0) }
    }
    internal fun clearOwnCopy() {
        val label = clipLabel ?: return
        try {
            if (clipboard.primaryClipDescription?.label?.toString() == label) clipboard.clearPrimaryClip()
        } catch (_: Exception) { /* Clipboard may be unavailable while the app is backgrounded. */ }
        clipLabel = null
        copiedOwner = null
    }
    override fun onCleared() { clearOwnCopy(); super.onCleared() }
}
