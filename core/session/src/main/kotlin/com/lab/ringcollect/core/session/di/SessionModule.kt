package com.lab.ringcollect.core.session.di

import com.lab.ringcollect.core.model.session.SystemTimeSource
import com.lab.ringcollect.core.model.session.TimeSource
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object SessionModule {
    @Provides
    @Singleton
    fun timeSource(): TimeSource = SystemTimeSource
}
