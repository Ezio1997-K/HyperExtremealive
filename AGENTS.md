# Agent 协作约定

本仓库工作目录用于 HyperExtreme Alive 的 Byron / HyperOS 3 兼容修复。当前诊断与验证状态见 [`docs/byron-hyperos3-recents-blur.md`](docs/byron-hyperos3-recents-blur.md)。

## 仓库和分支边界

- 用户 fork：`Ezio1997-K/HyperExtremealive`。
- 当前工作分支：`fix/miui-recents-blur-byron`。
- `XTG-xtg/HyperExtremealive` 是上游，只读参考；未经用户明确授权，不得向上游或任何 `main` 分支 push。
- 当前环境曾将 `origin` 配成上游；推送前必须核对远端 URL。优先使用名为 `fork`、URL 指向 `https://github.com/Ezio1997-K/HyperExtremealive.git` 的 remote。

## 每次协作的 Git 流程

1. 开始前运行 `git status --short --branch`、`git remote -v`，确认分支、工作区和远端；不要覆盖其他 Agent 或用户的未提交改动。
2. 同步前先运行 `git fetch fork`，检查目标分支与本地分支的差异。若是同一分支且工作区干净，可用 `git pull --ff-only fork <branch>`；若有冲突、分叉或未提交文件，先停下检查，不要盲目 pull、reset 或 rebase。
3. 并行 Agent 应各用独立分支或 worktree，并明确文件/任务边界；避免多人同时改同一文件。协调后再 cherry-pick、合并或按需顺序提交。
4. 按逻辑提交，并推送到用户 fork 的对应功能分支。push 前再次检查 `git remote -v`、目标分支和 `git status`；禁止 force-push，除非用户明确要求且确认影响。
5. push 后记录 commit、分支、构建/测试结果和未完成验证项，方便后续 Agent 从仓库恢复上下文。

## 设备和 ROM

目标 ROM 仅允许只读分析。不得刷机、改写 system/vendor 分区或执行其他设备侧高影响操作，除非用户另行明确授权。代码构建成功不等于真机修复成功；文档必须区分构建、安装和实际验证状态。