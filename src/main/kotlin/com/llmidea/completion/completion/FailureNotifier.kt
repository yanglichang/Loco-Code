package com.llmidea.completion.completion

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager

/**
 * 手动补全失败提示。
 *
 * 自动触发失败只更新状态(由 [com.llmidea.completion.conn.LlamaConnectionService] 负责),
 * 不弹通知;手动触发失败时显示一次可操作提示,并对相同原因做短时去重,
 * 避免连续按 alt+\ 导致通知刷屏。
 */
object FailureNotifier {

    private const val GROUP_ID = "LlmIdea"
    private const val DEDUP_WINDOW_MS = 10_000L

    @Volatile private var lastReason: String? = null
    @Volatile private var lastTimeMillis: Long = 0L

    fun notifyManualFailure(reason: String) {
        val now = System.currentTimeMillis()
        if (reason == lastReason && now - lastTimeMillis < DEDUP_WINDOW_MS) return
        lastReason = reason
        lastTimeMillis = now

        val app = ApplicationManager.getApplication()
        app.invokeLater {
            NotificationGroupManager.getInstance()
                .getNotificationGroup(GROUP_ID)
                .createNotification(
                    "LLM 补全不可用",
                    reason,
                    NotificationType.WARNING
                )
                .notify(null)
        }
    }
}
