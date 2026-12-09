package com.lab.ringcollect.core.model

/** 同步阶段（契约 §4.1）。同时对应 `sync_session.stage_reached`。 */
enum class SyncStage { SCANNING, CONNECTING, AUTHENTICATING, CHECKING, TIME_SYNC, DOWNLOADING, FINISHING }

/** 同步错误码（契约 §4.1）。同时对应 `sync_session.error`。 */
enum class SyncError(val userMessage: String) {
    BT_OFF("蓝牙未开启"),
    PERMISSION_DENIED("缺少蓝牙权限"),
    DEVICE_NOT_FOUND("没有搜到戒指，请确认戒指在身边且有电"),
    OURA_CAPTURE_NOT_INSTALLED("没有找到配套采集，请联系研究员安装"),
    OURA_CAPTURE_NOT_READY("请先打开一次配套采集，再回来同步"),          // 导出接口未就绪
    OURA_CAPTURE_NO_PERMISSION("本 App 与 配套采集版本不匹配，请联系研究员"), // 签名不一致
    OURA_CAPTURE_INVALID_ARCHIVE("配套采集数据校验未通过，请重新导出后再导入"),
    OURA_CAPTURE_ZIP_INCOMPLETE("所选文件不是完整的 配套采集导出包，请用采集数据助手重新导出"),
    OURA_CAPTURE_IMPORT_CANCELLED("已取消选择文件"),
    OURA_CAPTURE_NO_NEW_ZIP("未找到新的配套采集 导出文件，请先在助手内导出"),
    /** 采集文件非前缀追加导致多版本共存（契约 §10.3，记入 `sync_session.error`）。 */
    CAPTURE_FILE_REWRITTEN("部分 配套采集文件被重新导出，已保留多个版本"),
    OURA_NOT_SYNCED("配套采集已超过 18 小时没有同步，请按研究员说明重新导入"),
    DEVICE_BUSY("戒指正被其他 App 占用，稍后自动重试"),          // 仅备用直连方案
    AUTH_KEY_INVALID("戒指密钥已失效，请联系研究员重新导入"),       // 仅备用直连方案
    RING_FACTORY_STATE("戒指处于出厂状态，请联系研究员"),          // 仅备用直连方案
    BOUND_BY_OTHER("戒指已被其他手机绑定，请联系研究员"),          // XALGO 绑定 result=3
    BATCH_INCOMPLETE("传输中断，下次会自动续传"),                 // Oura 无汇总帧；XALGO CRC 错误
    PROTOCOL_ERROR("戒指返回了无法识别的数据，已保存原始数据"),
    OWNER_BOUNDARY_REQUIRED("无法确认历史数据归属，请联系研究人员建立新的采集边界"),
    STORAGE_FULL("手机存储空间不足"),
    TIMEOUT("戒指响应超时"),
}

open class RingException(val error: SyncError, cause: Throwable? = null) : Exception(error.name, cause)
