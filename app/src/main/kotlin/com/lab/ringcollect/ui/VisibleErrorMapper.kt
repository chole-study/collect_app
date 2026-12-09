package com.lab.ringcollect.ui

/** Raw exceptions are diagnostic input only, never visible copy. */
object VisibleErrorMapper {
    fun operation(error: Throwable): String = when (error) {
        is SecurityException -> "权限未开启，请在系统设置中授权后重试。"
        else -> "操作未完成，请确认设备状态后重试。"
    }
    fun referenceUnavailable(): String = "参考戒指数据暂不可用，请重新关联设备后重试。"
    fun exportFailure(progress: com.lab.ringcollect.core.model.repo.ExportProgress.Failed): String =
        if (progress.reasonCode != null) referenceUnavailable()
        else progress.message.takeIf { it in exportFailures } ?: "导出失败，请稍后重试。"
    private val exportFailures = setOf(
        "请联系研究人员重新扫码", "未配置上传，请使用本地导出", "尚未入组，无法导出",
        "本次入组尚未确认知情同意，无法导出", "找不到这次入组", "入组已变化，请重新导出。",
        "当前入组没有已保存的自研戒指数据。请先连接并同步，或单独导出参考戒指。",
        "当前入组没有已导入的参考戒指数据。请先连接并读取，或单独导出自研戒指。",
    )
    fun exportStage(stage: com.lab.ringcollect.core.model.repo.ExportStage): String = when (stage) {
        com.lab.ringcollect.core.model.repo.ExportStage.SYNCING -> "正在读取采集数据…"
        com.lab.ringcollect.core.model.repo.ExportStage.COLLECTING -> "正在整理采集数据…"
        com.lab.ringcollect.core.model.repo.ExportStage.PACKING -> "正在打包并加密…"
        com.lab.ringcollect.core.model.repo.ExportStage.SAVING -> "正在保存加密文件…"
        com.lab.ringcollect.core.model.repo.ExportStage.UPLOADING -> "已加入上传队列"
        else -> "正在处理加密导出…"
    }
    fun enrollment(reason: com.lab.ringcollect.core.model.repo.EnrollFailure): String = when (reason) {
        com.lab.ringcollect.core.model.repo.EnrollFailure.INVALID_FORMAT -> "二维码无效"
        com.lab.ringcollect.core.model.repo.EnrollFailure.UNSUPPORTED_VERSION -> "二维码版本不支持，请联系研究人员"
        com.lab.ringcollect.core.model.repo.EnrollFailure.MISSING_FIELD -> "二维码缺少必要信息"
        com.lab.ringcollect.core.model.repo.EnrollFailure.ALREADY_ENROLLED -> "这台手机已经入组"
    }
    fun exportName(id: Long): String = "加密采集文件 $id"
}
