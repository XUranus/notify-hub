---
sidebar_position: 16
title: 贡献指南
---

# 贡献指南

感谢你考虑为 NotifyHub 做贡献。

## 开始之前

1. Fork 仓库并创建功能分支。
2. 阅读 [开发指南](/development) 了解环境与约定。
3. 提交 PR 前运行相关检查：

```bash
cd crates
cargo test --workspace
cargo check --workspace

cd ../web
pnpm install
pnpm typecheck
pnpm build
```

## 报告问题

提交 issue 时请包含：

- 复现步骤
- 预期行为与实际行为
- NotifyHub 版本（`git rev-parse HEAD` 或服务启动日志）
- 相关服务端/客户端日志（不要包含密码、JWT、API Key 或渠道凭据）

## Pull Request 检查清单

- [ ] 测试覆盖新功能或回归问题
- [ ] `cargo test --workspace` 通过
- [ ] `cargo check --workspace` 通过
- [ ] Web `pnpm typecheck` 与 `pnpm build` 通过
- [ ] 没有记录或返回敏感数据（密码、令牌、密钥）
- [ ] 用户可见文案已加入 i18n 资源文件
- [ ] 相关文档已更新

## 代码规范

### Rust

- 使用 `rustfmt` 与 `clippy`。
- 路由返回 `Result<Json<ApiResponse<T>>, AppError>`。
- 使用 `serde(rename_all = "camelCase")`；数据库使用 `sqlx`，schema 变更写入迁移。
- 不要记录密码、JWT、API Key 或渠道配置凭据。

### TypeScript

- 使用 ESM 与函数组件；所有用户可见字符串走 i18n。
- Web 为 React 18，Desktop UI 为 React 19，修改依赖时注意类型版本隔离。

### 安全

- 密码必须使用 argon2/bcrypt 哈希。
- JWT 使用配置的密钥签名并通过数据库校验用户和改密时间。
- 渠道凭据会存储在 SQLite 中；管理 API 必须掩码敏感字段，禁止记录原始配置。
- 上传文件路径必须校验归属并防止路径穿越。

## 提交规范

使用 Conventional Commits，例如：

```text
fix(desktop): handle startup backlog notifications
feat(server): add channel quota endpoint
docs(api): update token expiration fields
```

## 许可证

参与贡献即表示你同意项目许可证条款。
