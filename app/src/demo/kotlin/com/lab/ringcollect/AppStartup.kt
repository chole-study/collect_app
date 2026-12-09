package com.lab.ringcollect

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject

/** demo 变体：没有同步服务，也没有导出临时文件；只启动（内存里的）会话计时器。 */
class AppStartup @Inject constructor(
    @ApplicationContext private val context: Context,
    private val sessionStartup: SessionStartup,
) {
    fun run() {
        CameraCaptureFiles.forContext(context).cleanColdStart()
        sessionStartup.start()
        com.lab.ringcollect.reminder.CollectionReminderScheduler.ensure(context)
    }
}
