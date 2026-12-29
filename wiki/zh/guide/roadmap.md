---
title: "路线图"
description: "CoSec 8.x 的核心变化、8.x 当前进展，以及 7.x 用户现在该做什么。"
---

# 路线图 {#roadmap}

面向正在使用 CoSec 7.x 或正在评估 CoSec、希望了解 8.x 能力与承诺的团队。后续 8.x 计划跟踪在贡献者路线图 [`docs/roadmap.md`](https://github.com/Ahoo-Wang/CoSec/blob/main/docs/roadmap.md) 中，设计决策记录在各份 [RFC](https://github.com/Ahoo-Wang/CoSec/tree/main/docs/rfc) 中。本页与 RFC 不一致时，以 RFC 为准。

## 8.0 是什么 {#what-8-0-is}

8.0 是 CoSec 的一次彻底重新设计，不以兼容 7.x 为目标：它遵循目标架构，而非 7.x 的行为（[RFC 0008](https://github.com/Ahoo-Wang/CoSec/blob/main/docs/rfc/0008-conformance-and-direct-build.md)）。正确性由 8.0 规范定义，并由一致性测试套件验证。主要变化包括：

- **纯函数决策引擎。** 授权是请求与内存中策略集的纯函数，不做任何 I/O（[RFC 0002](https://github.com/Ahoo-Wang/CoSec/blob/main/docs/rfc/0002-pure-engine.md)）。
- **基于绑定的扁平求值算法**，区分平台层与租户层，引入成员关系与作用域，取代 7.x 中全局策略、主体策略、角色权限的分层顺序（[RFC 0004](https://github.com/Ahoo-Wang/CoSec/blob/main/docs/rfc/0004-unified-model.md)）。
- **强类型条件 AST、`service:verb` 动作与编译执行**，取代 OGNL、SpEL 与自定义匹配器（[RFC 0005](https://github.com/Ahoo-Wang/CoSec/blob/main/docs/rfc/0005-condition-ast.md)）。
- **策略快照**，取代每个请求读取一次仓库（[RFC 0003](https://github.com/Ahoo-Wang/CoSec/blob/main/docs/rfc/0003-policy-snapshot.md)）。
- **协程 Pipeline**：`Indeterminate` 决策返回 `503`，限流作为 Permit 之后的义务运行，决策监听器取代装饰器链（[RFC 0006](https://github.com/Ahoo-Wang/CoSec/blob/main/docs/rfc/0006-coroutine-pipeline.md)）。
- CoSec 写出的错误响应一律使用 **RFC 9457 `problem+json`**。
- **控制面**：提供修订记录、发布前影子窗口以及授出分析，确保任何人授予的权限不超过自己所持有的范围（[RFC 0007](https://github.com/Ahoo-Wang/CoSec/blob/main/docs/rfc/0007-control-plane.md)）。
- 网关与控制面镜像支持 **JDK AOT 缓存**，每次构建均由 CI 验证（[RFC 0001](https://github.com/Ahoo-Wang/CoSec/blob/main/docs/rfc/0001-target-architecture.md)）。Spring AOT 与 GraalVM 原生镜像暂不支持，计划在后续 8.x 版本中支持。

7.x 应用必须进行迁移：策略、权限与配置结构均有变化，`cosec-migrate` 负责把 7.x 数据转换为 8.x 格式。[升级](../operations/upgrading.md)列出了每项变化及迁移步骤。

## 8.0 的现状 {#where-8-0-stands}

8.x 系列已在 `main` 发布，当前版本为 [`8.1.2`](https://github.com/Ahoo-Wang/CoSec/releases/tag/v8.1.2)，基于 Spring Boot 4.2 与 CoCache 8.2 构建：

- [`8.0.0`](https://github.com/Ahoo-Wang/CoSec/releases/tag/v8.0.0)（2026-11-26）交付了上述目标架构，并确定了公共 API 边界（[稳定性等级](../architecture/extending.md#stability-levels)）。
- [`8.0.1`](https://github.com/Ahoo-Wang/CoSec/releases/tag/v8.0.1) 加固了运行时、控制面、存储、适配器及 TypeScript 客户端的边界场景。
- [`8.1.0`](https://github.com/Ahoo-Wang/CoSec/releases/tag/v8.1.0) 冻结了 `cosec-gateway` 边缘契约，为网关镜像新增了外部插件目录（`/opt/cosec-gateway-server/plugins`），并新增 `ServerWebExchanges.securityContextOrNull(Map<String, *>)` 以从 `RequestData.attributes` 读取已校验的 `SecurityContext`。
- [`8.1.1`](https://github.com/Ahoo-Wang/CoSec/releases/tag/v8.1.1) 修复了两项控制面安全绕过（租户文档授出分析的条件等价性检查，以及启用转发头时的连接端口校验，见[从 8.0.0、8.0.1 或 8.1.0 升级之后](../operations/upgrading.md#after-an-upgrade-from-8-1-0)），并同步修正了文档与 skill。
- [`8.1.2`](https://github.com/Ahoo-Wang/CoSec/releases/tag/v8.1.2) 修复了五项运行时与网关安全问题（路径参数中的编码分隔符、网关自有请求头的其他拼写、转发/回退路由的身份隔离、`ReadBody` 恢复已被剥离凭证以及 `LocalResponseCache` 跨调用方响应隔离，见[升级到 8.1.2](../operations/upgrading.md#an-upgrade-to-8-1-2)），并包含维护更新。

每次构建都会与上一个发布版（`cosec-previous`）在同一个 Redis 与同一网络下进行跨版本测试。后续 8.x 计划——外部 IdP/JWKS 支持、全局快照版本号以及实验性 API 转正——跟踪在 [`docs/roadmap.md`](https://github.com/Ahoo-Wang/CoSec/blob/main/docs/roadmap.md) 中。

## 发布策略 {#release-policy}

- **从 8.0.0 起遵循语义化版本。** 公共 API、`cosec.*` 属性与授权语义只在主版本中删除或变更；ABI 校验（`checkKotlinAbi`）保证每个发布库模块与其记录的转储一致。标为 `@ExperimentalCoSecApi` 的声明可能在次版本中变化，并会在发布说明中写明。
- **两个相邻次版本支持混合运行。** 从 8.0.0 起，`8.n` 与 `8.n+1` 可以在同一部署中并存，先升级哪一侧均可，并支持回滚一个次版本（[承诺什么](../operations/upgrading.md#what-is-promised)）。
- **8.x 不慢于 7.0。** 编译后的授权吞吐与 Pipeline 吞吐均保持在 7.0 的 100 % 及以上且不增加内存分配，由对比基准测试把关（[性能](../architecture/overview.md#performance)）。

## 给 7.x 用户 {#for-7-x-users}

- **升级到 8.x。** [升级](../operations/upgrading.md)提供了 7.x 迁移清单，并按领域列出全部变更；`cosec-migrate` 负责转换 7.x 数据。服务、网关与客户端按该页说明的顺序同步迁移。
- `7.x` 接收安全与关键修复直至 2027-05-26（`8.0.0` 发布后 6 个月）；`release/6.1.x` 仅接收安全修复（[`CONTRIBUTING.md`](https://github.com/Ahoo-Wang/CoSec/blob/main/CONTRIBUTING.md)）。
- 7.x 最新修复版本是 [7.0.2](https://github.com/Ahoo-Wang/CoSec/releases/tag/v7.0.2)：策略解码器会拒绝格式错误的策略（未知字段、应为列表处写了标量、重复键），而不再将其编译为更宽松的策略。在完成升级前请运行 7.0.2，并阅读其升级说明：已存入 Redis 的策略在重新发布前可能导致请求失败。
- 最新安全公告是 [GHSA-2293-jx8h-56m8](https://github.com/Ahoo-Wang/CoSec/security/advisories/GHSA-2293-jx8h-56m8)，已在 7.0.1 与 6.1.2 中修复。

## 如何跟进 {#how-to-follow}

- [RFC 索引](https://github.com/Ahoo-Wang/CoSec/tree/main/docs/rfc)：设计规范与决策记录。
- [`docs/roadmap.md`](https://github.com/Ahoo-Wang/CoSec/blob/main/docs/roadmap.md)：贡献者进度跟踪与后续 8.x 计划。
- GitHub 上的 [Issues](https://github.com/Ahoo-Wang/CoSec/issues) 与 [Pull Requests](https://github.com/Ahoo-Wang/CoSec/pulls)。
