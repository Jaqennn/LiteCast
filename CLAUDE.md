# CLAUDE.md

本项目的完整 AI 协作与发版规范维护在根目录 [`AGENTS.md`](AGENTS.md)，以下为核心必守规则（与 `AGENTS.md` 保持同步）：

## 发版与更新日志规则

1. **单一中文维护源**：根目录 [`CHANGELOG.md`](CHANGELOG.md) 是更新日志与电视机型适配记录的唯一维护源；**不要再新建或维护** `docs/release-notes/<version>.md`。
2. **中文结构化写法**：每次更新必须在 `CHANGELOG.md` 顶部新增 `## x.y.z` 段落，每条改动按 **问题现象 / 涉及机型与系统 / 解决方式** 用中文写清，重点保留实测电视型号、ABI、Android 版本及复测结论。
3. **自动发版触发方式**：
   - 更新 `app/build.gradle.kts` 中的 `versionName` 与递增后的 `versionCode`，并在 `CHANGELOG.md` 补齐对应 `## x.y.z` 中文段落（可运行 `python3 tools/extract_changelog.py CHANGELOG.md x.y.z <versionCode>` 预检）。
   - 使用 **`release: x.y.z`** 作为 commit message 提交并推送到 `main`。
   - **不要手动提前推送 `vx.y.z` Tag**：`Build` 工作流全绿通过后会自动触发 `.github/workflows/release.yml`，自动从 `CHANGELOG.md` 提取该版本中文正文、执行正式签名并创建 `vx.y.z` Tag 与 GitHub Release（挂载 `LiteCast.apk`）。

## 关键工程约束

- `minSdk = 21`、`targetSdk = 37`，`lintDebug` 使用 `app/lint-baseline.xml`，新增任何 Lint 报错（如 `NewApi` / `UnusedResources` / `QueryPermissionsNeeded`）都会阻断 CI。
- `DiagnosticActivity` 必须保持纯平台原生 View，不得绑定 `AirPlayService` 或加载 Native 库。
- 详见 [`AGENTS.md`](AGENTS.md)。
