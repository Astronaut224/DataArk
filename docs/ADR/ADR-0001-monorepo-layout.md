# ADR-0001：Monorepo 布局与模块物化策略

- 状态：已接受
- 日期：2026-11-23
- 决策人：T001 交付负责人（AI Agent）
- 关联：`docs/ARCHITECTURE.md`、`AGENTS.md`（目录契约）

## 背景

AGENTS.md 要求仓库采用 `frontend / backend / deploy / docs / tests / examples` 布局，工程标识使用
`dataark-web`、`dataark-server`、`dataark-engine`、`dataark-migrator`。T001 只交付基线能力，
同步引擎（Flink CDC 适配、历史补数）与 Kettle 迁移属于 T004/T007/T009。

## 决策

1. 目录采用 AGENTS.md 契约：`frontend/`（= `dataark-web`）、`backend/`、`deploy/`、`docs/`、`tests/`。
   仓库根目录名保留宿主既存的 `DataArk`，代码、镜像与制品统一使用 `dataark` 前缀。
2. `backend/` 为 Maven 聚合工程（`com.dataark:dataark-backend:0.2.0`），
   T001 仅声明 `dataark-server` 模块。
3. `dataark-engine` 与 `dataark-migrator` **暂不创建空模块**：在对应里程碑拿到真实代码与测试样例时，
   作为 Maven 子模块加入 `backend/pom.xml`，并同步更新架构文档中的映射表。
4. 前端为独立 pnpm 工程（`frontend/package.json#name = dataark-web`），不作为 pnpm workspace 多包管理。

## 理由

- 空 Maven 模块会“编译通过但没有任何行为”，容易被误判为已完成，违背“不创建只有外观的伪功能”。
- 工程标识已固定在 `spring.application.name`、`package.json#name`、镜像名与文档中，
  后续新增模块不需要重命名任何既有制品。
- 单包前端在 T001 体量下比 workspace 更简单；若 T010 出现多个前端包再评估引入 workspace。

## 后果

- 新增 `dataark-engine`/`dataark-migrator` 时需要：更新 `backend/pom.xml`、`docs/ARCHITECTURE.md` §2、
  本 ADR 或追加新 ADR。
- `backend/pom.xml` 已用注释标明预留模块，避免后来者误以为遗漏。
- CI 仅需构建现有模块；新增模块后 CI 自动覆盖（`mvn -f backend/pom.xml verify` 全反应堆）。
