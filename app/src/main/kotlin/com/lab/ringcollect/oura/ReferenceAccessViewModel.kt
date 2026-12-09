package com.lab.ringcollect.oura

import androidx.lifecycle.ViewModel
import com.lab.ringcollect.core.model.repo.ParticipantRepository
import com.lab.ringcollect.core.model.repo.ReferencePairingStore
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.first

@HiltViewModel
class ReferenceAccessViewModel @Inject constructor(
    val participants: ParticipantRepository,
    val pairings: ReferencePairingStore,
) : ViewModel() {
    suspend fun requireOwner(expected: Long) {
        val owner = participants.participant.first()
        check(expected > 0 && owner?.enrollmentId == expected && owner.consentAtUtcMs > 0) { "入组已变化，请重新操作" }
    }
}
