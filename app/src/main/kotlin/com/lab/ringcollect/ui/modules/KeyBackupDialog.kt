package com.lab.ringcollect.ui.modules

import androidx.compose.material3.*
import androidx.compose.runtime.Composable

@Composable
internal fun KeyBackupDialog(onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("备份当前入组解密密钥") },
        text = { Text("持有此密钥的人可以解密本次入组的采集文件。仅在可信设备上复制，并单独保存在安全位置；不要与采集文件一起发送。确认后密钥进入剪贴板，约一分钟后自动清除。") },
        confirmButton = { TextButton(onClick = onConfirm) { Text("确认并复制密钥") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}
