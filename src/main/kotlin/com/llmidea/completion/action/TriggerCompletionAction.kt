package com.llmidea.completion.action

import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.actionSystem.ex.ActionUtil

/**
 * 手动触发 inline 补全(默认快捷键 alt+\)。
 *
 * 关键点:转发的是 [IdeActions.ACTION_CALL_INLINE_COMPLETION],而不是
 * [IdeActions.ACTION_INSERT_INLINE_COMPLETION]。后者在 IC 2023.3 上只负责
 * "接受并插入当前已有 inline suggestion",不会创建新的 [InlineCompletionEvent.DirectCall];
 * 因此在没有 ghost text 时按 alt+\ 无效,在有 ghost text 时还会误接受旧建议。
 * ACTION_CALL_INLINE_COMPLETION 才是真正发起一次 DirectCall 请求的动作。
 */
class TriggerCompletionAction : AnAction() {

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        // 同步检查:目标动作、Editor、caret 都必须可用,否则禁用。
        val targetAction = ActionManager.getInstance().getAction(IdeActions.ACTION_CALL_INLINE_COMPLETION)
        e.presentation.isEnabled = e.getData(CommonDataKeys.EDITOR) != null && targetAction != null
    }

    override fun actionPerformed(e: AnActionEvent) {
        e.getData(CommonDataKeys.EDITOR) ?: return
        val callInline = ActionManager.getInstance()
            .getAction(IdeActions.ACTION_CALL_INLINE_COMPLETION) ?: return
        // 用 ActionPlaces.EDITOR_INLINE_CHOOSER 之类的语义化来源;这里直接用动作 id 作为来源标记,
        // 平台据此把本次调用归类为 DirectCall 而不是普通补全弹窗。
        ActionUtil.invokeAction(callInline, e.dataContext, "LlmIdea.TriggerCompletion", null, null)
    }
}
