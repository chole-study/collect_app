package com.lab.ringcollect.feature.sleep.di

import com.lab.ringcollect.feature.sleep.DefaultSleepRepository
import com.lab.ringcollect.feature.sleep.SleepRepository
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

@Module
@InstallIn(SingletonComponent::class)
abstract class SleepModule {
    @Binds abstract fun sleepRepository(impl: DefaultSleepRepository): SleepRepository
}
