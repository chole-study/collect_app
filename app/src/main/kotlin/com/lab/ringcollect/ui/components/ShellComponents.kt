package com.lab.ringcollect.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.lab.ringcollect.ui.theme.WarningContainer

@Composable
fun AlertBanner(text: String, warning: Boolean = false, onClick: () -> Unit = {}) {
    val bg = if (warning) WarningContainer else MaterialTheme.colorScheme.errorContainer
    Text(
        text = text,
        color = if (warning) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier
            .fillMaxWidth()
            .background(bg)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
    )
}

