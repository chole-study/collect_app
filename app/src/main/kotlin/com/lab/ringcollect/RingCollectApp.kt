package com.lab.ringcollect

import android.app.Application
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import dagger.hilt.android.HiltAndroidApp
import javax.inject.Inject
import timber.log.Timber

/** Hilt Application。WP-S 只做 Hilt 与 Timber 的初始化，不含业务逻辑。 */
@HiltAndroidApp
class RingCollectApp : Application(), Configuration.Provider {
    @Inject lateinit var workerFactory: HiltWorkerFactory
    /** 变体各自实现：standard 启动同步编排，demo 什么都不做。 */
    @Inject lateinit var startup: AppStartup

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()

    override fun onCreate() {
        super.onCreate()
        if (BuildConfig.DEBUG) {
            Timber.plant(Timber.DebugTree())
        }
        // 契约 §14：日志禁止打印密钥、auth_id、上传 token；release 不种植任何 Tree。

        // standard：通知渠道、2 小时周期同步任务、（已绑定自研戒指时）前台服务、清理导出临时文件；demo：无
        startup.run()
    }
}