package org.example.fireflyvpn

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.nekohasekai.libbox.Libbox
import org.example.fireflyvpn.network.SubscriptionParser
import org.example.fireflyvpn.util.NodeCompatibility
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * 逐个节点调用原生 checkConfig，用于定位会让核心 abort 的节点。
 * 每检查一个节点前先落盘一行，进程崩溃后最后一行就是问题节点。
 */
@RunWith(AndroidJUnit4::class)
class AiNodeConfigProbeTest {

    @Test
    fun probeNodes() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val workDir = File(context.filesDir, "sing-box").apply { mkdirs() }
        Libbox.setup(io.nekohasekai.libbox.SetupOptions().apply {
            basePath = workDir.absolutePath
            workingPath = workDir.absolutePath
            tempPath = context.cacheDir.absolutePath
        })

        val parser = SubscriptionParser(context)
        val probes = listOf("ai.txt", "jp.txt", "asia.txt", "us.txt", "all.txt")
        val out = File("/sdcard/firefly_probe.txt").apply { writeText("") }
        for (asset in probes) {
            val lines = context.assets.open("public_nodes/$asset")
                .bufferedReader().readLines().filter { it.isNotBlank() }
            lines.forEachIndexed { index, line ->
                val node = parser.parseNodeLink(line)
                if (node == null) {
                    out.appendText("PARSE_FAIL $asset $index\n")
                    return@forEachIndexed
                }
                out.appendText("CHECK $asset $index ${node.type} ${node.server}:${node.port}\n")
                val failure = runCatching { NodeCompatibility.check(node) }
                out.appendText(
                    if (failure.isSuccess) "OK $asset $index\n"
                    else "REJECT $asset $index ${failure.exceptionOrNull()?.message}\n"
                )
                Log.i("AiNodeProbe", "$asset $index ${node.server}:${node.port}")
            }
        }
        out.appendText("ALL_DONE\n")
    }
}
