package com.wangzan101.mika.task

import com.wangzan101.mika.cap.sandbox.WorkspaceKey
import com.wangzan101.mika.core.run.RunSpec

/** 单个子任务沿用对话文件。并行任务按运行编号分开挂载 /workspace。 */
internal fun RunSpec.outputWorkspace(parentWorkspace: WorkspaceKey): WorkspaceKey =
    if (parallelChild) WorkspaceKey.Conversation("child:${id.value}") else parentWorkspace
