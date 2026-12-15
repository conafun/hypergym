package com.hypergym.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val WarnOrange = Color(0xFFE07B00)   // 警告橙

/** 传输页：状态/存储 + intervals 同步 + 小米运动健康探测 + 日志 + 操作按钮（整页可滚动） */
@Composable
fun DebugScreen(state: UiState, callbacks: AppCallbacks, modifier: Modifier = Modifier) {
    LazyColumn(
        modifier = modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        item { PageHeader("传输", "手环联调 · 数据流日志") }

        item {
            BlockCard {
                val statusColor = when {
                    state.status.contains("断开") || state.status.contains("失败") || state.status.contains("未找到") -> Color(0xFFBA1A1A)
                    state.status.contains("已连接") -> HColors.Green
                    else -> HColors.TextPrimary
                }
                Text(state.status, fontSize = 15.sp, fontWeight = FontWeight.Bold, color = statusColor)
                Text(
                    state.storage,
                    fontSize = 12.sp,
                    color = if (state.storageSafe) HColors.Green else WarnOrange,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
        }

        item { IntervalsCard(state, callbacks) }

        item { MiCard(state, callbacks) }

        item {
            BlockCard {
                CardTitle("日志（P/S/I/W 码）")
                Spacer(Modifier.height(8.dp))
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    for (line in state.logLines) {
                        Text(
                            line,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            lineHeight = 16.sp,
                            color = HColors.TextPrimary,
                        )
                    }
                }
            }
        }

        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DiagButton("重连", HColors.Primary, Color.White, Modifier.weight(1f)) { callbacks.onReconnect() }
                    DiagButton("测试发送", HColors.Primary, Color.White, Modifier.weight(1f)) { callbacks.onSendTest() }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DiagButton("清除", HColors.Card, HColors.TextPrimary, Modifier.weight(1f)) { callbacks.onClear() }
                    DiagButton("数据目录", HColors.Card, HColors.TextPrimary, Modifier.weight(1f)) { callbacks.onPickFolder() }
                    DiagButton("重扫目录", HColors.Card, HColors.TextPrimary, Modifier.weight(1f)) { callbacks.onReload() }
                }
            }
        }
    }
}

/** intervals.icu 同步：API key 已内置时只剩自动同步开关 + 补传按钮 */
@Composable
private fun IntervalsCard(state: UiState, callbacks: AppCallbacks) {
    BlockCard {
        CardTitle("intervals.icu 同步")
        Spacer(Modifier.height(8.dp))
        if (state.intervalsBuiltin) {
            Text(
                "API key 已内置，手环数据落盘后自动推送（无需填写）",
                fontSize = 11.sp,
                color = HColors.TextSecondary,
            )
            Spacer(Modifier.height(6.dp))
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("API key", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = HColors.TextPrimary, modifier = Modifier.width(72.dp))
                IcuField(
                    value = state.intervalsKey,
                    hint = "intervals.icu → Settings → Developer Settings",
                    password = true,
                    modifier = Modifier.weight(1f),
                ) { callbacks.onIntervalsConfig(it, state.intervalsAthlete, state.intervalsAuto) }
            }
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Athlete id", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = HColors.TextPrimary, modifier = Modifier.width(72.dp))
                IcuField(
                    value = state.intervalsAthlete,
                    hint = "0 = 这个 key 自己的账号",
                    modifier = Modifier.weight(1f),
                ) { callbacks.onIntervalsConfig(state.intervalsKey, it, state.intervalsAuto) }
            }
            Spacer(Modifier.height(6.dp))
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("自动同步", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = HColors.TextPrimary, modifier = Modifier.width(72.dp))
            Spacer(Modifier.weight(1f))
            Switch(
                checked = state.intervalsAuto,
                onCheckedChange = { callbacks.onIntervalsConfig(state.intervalsKey, state.intervalsAthlete, it) },
            )
        }
        Spacer(Modifier.height(2.dp))
        Text(
            state.intervalsStatus,
            fontSize = 11.sp,
            color = if (state.intervalsKey.isBlank() && !state.intervalsBuiltin) WarnOrange else HColors.Green,
        )
        Spacer(Modifier.height(8.dp))
        DiagButton("补传全部历史", HColors.Card, HColors.TextPrimary, Modifier.fillMaxWidth()) { callbacks.onIntervalsBackfill() }
    }
}

/** 小米运动健康：登录 + 每晚 22:00 自动同步 + 手动同步 + 原始数据探测 */
@Composable
private fun MiCard(state: UiState, callbacks: AppCallbacks) {
    BlockCard {
        CardTitle("小米运动健康 → intervals.icu")
        Spacer(Modifier.height(6.dp))
        Text(
            state.miStatus,
            fontSize = 11.sp,
            color = if (state.miLogin) HColors.Green else WarnOrange,
        )
        Spacer(Modifier.height(2.dp))
        Text(state.miSyncInfo, fontSize = 11.sp, color = HColors.TextSecondary)
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DiagButton(
                if (state.miLogin) "重新登录" else "登录小米账号",
                HColors.Primary, Color.White, Modifier.weight(1f),
            ) { callbacks.onMiLogin() }
            DiagButton("立即同步", HColors.Card, HColors.TextPrimary, Modifier.weight(1f)) { callbacks.onMiSyncNow() }
        }
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            DiagButton("回填 30 天", HColors.Card, HColors.TextPrimary, Modifier.weight(1f)) { callbacks.onMiBackfill() }
            DiagButton("探测原始数据", HColors.Card, HColors.TextPrimary, Modifier.weight(1f)) { callbacks.onMiProbe() }
        }
        Spacer(Modifier.height(6.dp))
        DiagButton("分享探测结果", HColors.Card, HColors.TextPrimary, Modifier.fillMaxWidth()) { callbacks.onMiShareProbe() }
        Spacer(Modifier.height(4.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("每晚 22:00 自动同步", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = HColors.TextPrimary)
            Spacer(Modifier.weight(1f))
            Switch(checked = state.miAuto, onCheckedChange = { callbacks.onMiAutoChange(it) })
        }
    }
}

@Composable
private fun IcuField(
    value: String,
    hint: String,
    modifier: Modifier = Modifier,
    password: Boolean = false,
    onChange: (String) -> Unit,
) {
    Box(
        modifier
            .height(34.dp)
            .clip(RoundedCornerShape(9.dp))
            .background(HColors.Background)
            .border(1.dp, HColors.Border, RoundedCornerShape(9.dp))
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        if (value.isEmpty()) {
            Text(hint, fontSize = 10.5.sp, color = HColors.TextSecondary, maxLines = 1)
        }
        BasicTextField(
            value = value,
            onValueChange = onChange,
            singleLine = true,
            textStyle = TextStyle(fontSize = 12.sp, color = HColors.TextPrimary),
            visualTransformation = if (password) PasswordVisualTransformation() else VisualTransformation.None,
            cursorBrush = SolidColor(HColors.Primary),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun DiagButton(
    text: String,
    bg: Color,
    fg: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(12.dp),
        color = bg,
        shadowElevation = if (bg == HColors.Card) 1.dp else 0.dp,
        onClick = onClick,
    ) {
        Box(Modifier.fillMaxWidth().padding(vertical = 12.dp), contentAlignment = Alignment.Center) {
            Text(text, fontSize = 13.sp, fontWeight = FontWeight.Bold, color = fg)
        }
    }
}
