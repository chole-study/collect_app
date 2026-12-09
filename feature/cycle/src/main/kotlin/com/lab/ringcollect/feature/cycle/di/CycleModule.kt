package com.lab.ringcollect.feature.cycle.di

import com.lab.ringcollect.feature.cycle.AndroidPhotoSanitizer
import com.lab.ringcollect.feature.cycle.CycleRepository
import com.lab.ringcollect.feature.cycle.DefaultCycleRepository
import com.lab.ringcollect.feature.cycle.PhotoSanitizer
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

@Module
@InstallIn(SingletonComponent::class)
abstract class CycleModule {
    @Binds abstract fun cycleRepository(impl: DefaultCycleRepository): CycleRepository
    @Binds abstract fun photoSanitizer(impl: AndroidPhotoSanitizer): PhotoSanitizer
}
