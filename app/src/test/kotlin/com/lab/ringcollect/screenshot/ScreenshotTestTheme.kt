package com.lab.ringcollect.screenshot

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.sp
import androidx.compose.material3.LocalTextStyle
import com.lab.ringcollect.R
import com.lab.ringcollect.ui.theme.Bg
import com.lab.ringcollect.ui.theme.LightColors
import androidx.compose.ui.Modifier

@Composable
fun ScreenshotTestTheme(content: @Composable () -> Unit) {
    val family = FontFamily(Font(R.font.noto_sans_sc_regular))
    val base = TextStyle(fontFamily = family, fontSize = 14.sp)
    CompositionLocalProvider(LocalTextStyle provides base) {
        MaterialTheme(colorScheme = LightColors) {
            Surface(modifier = Modifier.fillMaxSize(), color = Bg, content = content)
        }
    }
}
