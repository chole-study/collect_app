package com.lab.ringcollect.di

import com.lab.ringcollect.core.model.session.SessionCompletionSync
import com.lab.ringcollect.core.sync.DefaultSessionCompletionSync
import com.lab.ringcollect.core.model.session.RingSessionMarker
import com.lab.ringcollect.core.sync.XalgoRingSessionMarker
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/**
 * standard 变体：会话 / 附件仓库由 `:core:db`（Room）提供；戒指会话命令通过真实适配器，逐次握手检查ext_ver2/MARK_ONLY能力；旧固件明确降级。
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class SessionBindingsModule {
    @Binds
    abstract fun sessionCompletionSync(impl: DefaultSessionCompletionSync): SessionCompletionSync

    @Binds
    abstract fun ringSessionMarker(impl: XalgoRingSessionMarker): RingSessionMarker
}
