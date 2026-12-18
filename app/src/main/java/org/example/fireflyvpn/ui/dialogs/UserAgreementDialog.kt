package org.example.fireflyvpn.ui.dialogs

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import org.example.fireflyvpn.ui.theme.Primary

/** 内置/公共节点风险文案：协议、首次连接确认、节点列表共用同一口径。 */
const val PUBLIC_NODE_RISK_TEXT =
    "内置/公共节点由第三方或公开来源提供，不受本应用控制：节点运营者可能看到" +
        "你的出口流量元数据（访问目标、时间、流量大小），未加密（HTTP）内容甚至" +
        "可能被查看或篡改；同一出口 IP 被多人共用，也可能触发网站风控或连带封禁。" +
        "请勿经公共节点登录重要账号或传输敏感信息，重要场景请使用自己可信的节点。"

@Composable
fun UserAgreementDialog(
    onAgree: () -> Unit,
    onDisagree: () -> Unit
) {
    AlertDialog(
        onDismissRequest = {}, // 不允许点击外部关闭
        title = {
            Text(
                text = "使用协议",
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
            ) {
                Text(
                    text = "本应用提供网络加速代理服务，旨在保护用户隐私。请在遵守所在地法律法规的前提下使用。\n\n" +
                            "本应用仅限于学习、娱乐等合法合规用途。用户因使用本应用而产生的任何行为及后果均由用户自行承担。\n\n" +
                            "如因违反当地法律法规或用于任何违法违规用途，本应用不承担任何责任。\n\n" +
                            "【公共节点风险】" + PUBLIC_NODE_RISK_TEXT + "\n\n" +
                            "【隐私说明】智能分流模式下，国内域名/IP 将直连、不经隧道，" +
                            "本地网络可看到这类连接的目标；全局代理模式下全部流量经节点。" +
                            "测速、解锁/IP 检测等功能会向第三方服务发起请求，对方能看到" +
                            "请求来源 IP（直连时为你的真实 IP，经节点时为节点出口 IP）。\n\n" +
                            "安装并使用本应用即视为您已阅读、理解并同意本协议；如不同意，请立即停止使用并从设备中删除本应用。",
                    fontSize = 15.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    lineHeight = 22.sp
                )
            }
        },
        confirmButton = {
            Button(
                onClick = onAgree,
                colors = ButtonDefaults.buttonColors(containerColor = Primary)
            ) {
                Text("同意协议", color = Color.White)
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDisagree
            ) {
                Text("不同意", color = Color.Red)
            }
        },
        containerColor = MaterialTheme.colorScheme.surface,
        titleContentColor = MaterialTheme.colorScheme.onSurface,
        textContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        properties = DialogProperties(
            dismissOnBackPress = false,
            dismissOnClickOutside = false
        )
    )
}

/** 首次连接内置/公共节点前的风险确认；确认状态由设置存储记录，只弹一次。 */
@Composable
fun PublicNodeRiskDialog(
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = "公共节点风险提示",
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface
            )
        },
        text = {
            Text(
                text = PUBLIC_NODE_RISK_TEXT + "\n\n确认后将继续连接，且不再重复提示。",
                fontSize = 15.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                lineHeight = 22.sp
            )
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                colors = ButtonDefaults.buttonColors(containerColor = Primary)
            ) {
                Text("我已知晓，继续连接", color = Color.White)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("取消", color = Color.Red)
            }
        },
        containerColor = MaterialTheme.colorScheme.surface,
        titleContentColor = MaterialTheme.colorScheme.onSurface,
        textContentColor = MaterialTheme.colorScheme.onSurfaceVariant
    )
}
