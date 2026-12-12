# v24 Host 首帧 system prompt（2026-12-12，最终提示词复跑）

## main

文件：`/Users/lijinzhao/.config/moss/dsh-poc/sessions/--private-tmp-v24-local-storage-tenants-t_default-principals-p_3a4b6ef7704e-workspace--/v24_local_main_mxkj1p50/session.v4.jsonl.zstd`

blocks: 19
- [17] len=758 :: ## Moss 会话通用规则
- [18] len=832 :: ## 你的角色：主会话（MAIN）
  contains 你的角色：主会话（MAIN）: true
  contains 你的角色：项目会话（WORKER）: false
  contains 你的角色：子代理（SUBAGENT）: false

## worker

文件：`/Users/lijinzhao/.config/moss/dsh-poc/sessions/--private-tmp-v24-local-storage-tenants-t_default-principals-p_3a4b6ef7704e-workspace-tasks-t_5fe988d9b960--/v24_local_worker_mxkj1p50/session.v4.jsonl.zstd`

blocks: 19
- [17] len=758 :: ## Moss 会话通用规则
- [18] len=533 :: ## 你的角色：项目会话（WORKER）
  contains 你的角色：主会话（MAIN）: false
  contains 你的角色：项目会话（WORKER）: true
  contains 你的角色：子代理（SUBAGENT）: false

## helper

文件：`/Users/lijinzhao/.config/moss/dsh-poc/sessions/--private-tmp-v24-local-storage-tenants-t_default-principals-p_3a4b6ef7704e-workspace-tasks-t_5fe988d9b960--/v24_local_helper_mxkj1p50/session.v4.jsonl.zstd`

blocks: 15
- [1] len=29 :: You are a delegated subagent.
- [13] len=758 :: ## Moss 会话通用规则
- [14] len=253 :: ## 你的角色：子代理（SUBAGENT）
  contains 你的角色：主会话（MAIN）: false
  contains 你的角色：项目会话（WORKER）: false
  contains 你的角色：子代理（SUBAGENT）: true
