# 载数方舟（DataArk）

开始任何任务前先读 [docs/DEVELOPMENT-PROGRESS.md](docs/DEVELOPMENT-PROGRESS.md)：协作规则、安全红线、质量门禁、版本基线、交付进度与遗留台账都在这里。

相关文档：

- 产品范围与验收口径：[docs/PRD.md](docs/PRD.md)
- 架构与模块边界：[docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)
- 决策依据：[docs/ADR/](docs/ADR/)
- 前端界面规范（改 `frontend/` 必读）：[docs/UI-GUIDELINES.md](docs/UI-GUIDELINES.md)

前端界面约束：`bash tests/ci/check-ui-guardrails.sh`（CI 已执行）。

## 铁律：结论必须来自实测，不用手册推断代替验证

- **「某版本 / 某环境 / 某组件能不能跑」类结论，必须有一条真实实例的证据**（可复现的命令 + 真实输出），否则只能写「未验证」。
- **结论分三级，措辞不能混**：
  - **已验证**：必须附实例与命令输出（版本号、关键查询、现象）；
  - **未验证**：明确写「未验证」，不得用「应该/一般/通常」包装成结论；
  - **推断**：只允许出现在分析过程里，不得写进给用户的结论、界面文案或运维文档。
- 手册、迁移说明、反编译、类比推理**只能用来提出假设**，不能用来下结论。涉及版本兼容、语法可用性、第三方组件行为，先跑最小验证（起一个实例 / 跑一条命令 / 拉一版 jar 反编译对照），再决定改不改代码。
- 文档与实测冲突时以实测为准，并回头修正文档。出错后先回滚建立在错误前提上的实现（补丁、开关、文档、打包钩子），再写正确结论。
- 反例：[ADR-0056](docs/ADR/ADR-0056-mysql84-source-compatibility.md)（MySQL 8.4 能否做 CDC 源库，连续判错两次）。
