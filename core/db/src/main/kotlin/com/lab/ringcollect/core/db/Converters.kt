package com.lab.ringcollect.core.db

import androidx.room.TypeConverter
import com.lab.ringcollect.core.model.Metric
import com.lab.ringcollect.core.model.RingType
import com.lab.ringcollect.core.model.SampleSource
import com.lab.ringcollect.core.model.SyncError
import com.lab.ringcollect.core.model.SyncStage
import com.lab.ringcollect.core.model.LabelType
import com.lab.ringcollect.core.model.WaveformKind
import com.lab.ringcollect.core.model.repo.SyncTrigger
import com.lab.ringcollect.core.model.repo.UploadStatus

class DbConverters {
    @TypeConverter fun ringTypeToString(v: RingType) = v.name
    @TypeConverter fun stringToRingType(v: String) = RingType.valueOf(v)

    @TypeConverter fun metricToString(v: Metric) = v.name
    @TypeConverter fun stringToMetric(v: String) = Metric.valueOf(v)

    @TypeConverter fun sampleSourceToString(v: SampleSource) = v.name
    @TypeConverter fun stringToSampleSource(v: String) = SampleSource.valueOf(v)

    @TypeConverter fun labelTypeToString(v: LabelType) = v.name
    @TypeConverter fun stringToLabelType(v: String) = LabelType.valueOf(v)

    @TypeConverter fun waveformKindToString(v: WaveformKind) = v.name
    @TypeConverter fun stringToWaveformKind(v: String) = WaveformKind.valueOf(v)

    @TypeConverter fun syncStageToString(v: SyncStage?) = v?.name
    @TypeConverter fun stringToSyncStage(v: String?) = v?.let(SyncStage::valueOf)

    @TypeConverter fun syncErrorToString(v: SyncError?) = v?.name
    @TypeConverter fun stringToSyncError(v: String?) = v?.let(SyncError::valueOf)

    @TypeConverter fun syncTriggerToString(v: SyncTrigger) = v.name
    @TypeConverter fun stringToSyncTrigger(v: String) = SyncTrigger.valueOf(v)

    @TypeConverter fun uploadStatusToString(v: UploadStatus) = v.name
    @TypeConverter fun stringToUploadStatus(v: String) = UploadStatus.valueOf(v)
}
