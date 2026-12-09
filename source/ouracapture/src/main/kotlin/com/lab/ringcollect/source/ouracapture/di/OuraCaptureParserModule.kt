package com.lab.ringcollect.source.ouracapture.di

import com.lab.ringcollect.core.model.CaptureParser
import com.lab.ringcollect.source.ouracapture.parse.CaptureFileReader
import com.lab.ringcollect.source.ouracapture.parse.FileCaptureFileReader
import com.lab.ringcollect.source.ouracapture.parse.ble.BleEventsParser
import com.lab.ringcollect.source.ouracapture.parse.cloud.CloudBodyParser
import com.lab.ringcollect.source.ouracapture.parse.parsed.ParsedOutputParser
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet

@Module
@InstallIn(SingletonComponent::class)
abstract class OuraCaptureParserModule {
    @Binds
    abstract fun bindCaptureFileReader(impl: FileCaptureFileReader): CaptureFileReader

    @Binds
    @IntoSet
    abstract fun bindBleEventsParser(impl: BleEventsParser): CaptureParser

    @Binds
    @IntoSet
    abstract fun bindParsedOutputParser(impl: ParsedOutputParser): CaptureParser

    @Binds
    @IntoSet
    abstract fun bindCloudBodyParser(impl: CloudBodyParser): CaptureParser
}
