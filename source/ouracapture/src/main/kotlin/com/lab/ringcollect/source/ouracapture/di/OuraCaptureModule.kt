package com.lab.ringcollect.source.ouracapture.di

import com.lab.ringcollect.core.model.CaptureSource
import com.lab.ringcollect.source.ouracapture.provider.ProviderOuraCaptureSource
import com.lab.ringcollect.source.ouracapture.saf.NoOpSafImportLauncher
import com.lab.ringcollect.source.ouracapture.saf.SafImportLauncher
import com.lab.ringcollect.source.ouracapture.saf.SafZipCaptureSource
import com.lab.ringcollect.source.ouracapture.store.CaptureStore
import com.lab.ringcollect.source.ouracapture.store.FileCaptureStore
import com.lab.ringcollect.source.ouracapture.verify.CaptureArchiveVerifier
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Named
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class OuraCaptureBindingsModule {
    @Binds
    @Singleton
    abstract fun bindCaptureSource(impl: SafZipCaptureSource): CaptureSource

    @Binds
    @Singleton
    abstract fun bindCaptureStore(impl: FileCaptureStore): CaptureStore

    // CaptureFileIndex 由 :core:sync 的 RoomCaptureFileIndex 绑定（D9 #1，WP4）；
    // JsonCaptureFileIndex 仅保留给 WP1 单元测试/无数据库场景，不再默认绑定。

    @Binds
    @Singleton
    abstract fun bindSafLauncher(impl: NoOpSafImportLauncher): SafImportLauncher
}

@Module
@InstallIn(SingletonComponent::class)
object OuraCaptureModule {
    @Provides
    @Singleton
    fun provideCaptureArchiveVerifier(): CaptureArchiveVerifier = CaptureArchiveVerifier()

    @Provides
    @Singleton
    @Named("provider_capture_source")
    fun provideProviderCaptureSource(impl: ProviderOuraCaptureSource): CaptureSource = impl
}
