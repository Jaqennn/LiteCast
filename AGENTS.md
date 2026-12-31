# AI Agent 协作与发版规范（LiteCast）

本仓库欢迎任何 AI 编程工具（Antigravity / Claude Code / Codex / GPT / Cursor 等）协作维护。修改代码或发布新版本时，请严格遵守以下规范。

## 1. 更新日志规范（单一维护源）

- **唯一维护源**：根目录 [`CHANGELOG.md`](CHANGELOG.md) 是中文更新日志与机型适配记录的唯一维护源。
- **不再维护独立发布说明文件**：不要再新建或修改 `docs/release-notes/<version>.md`（该目录下的历史文件仅作归档保留）。
- **必须使用中文并按固定结构记录**：每次发版在 `CHANGELOG.md` 顶部新增 `## <YYYY.MM.DD>`（当天热修为 `## <YYYY.MM.DD.2>`）段落，每项更新按以下三要素写清，重点沉淀实测电视型号与安卓版本信息：
  - **问题现象**：客观描述复现路径、报错表现或故障断点。
  - **涉及机型与系统**：写明实测电视品牌/型号、芯片或 ABI（如 32 位 `armeabi-v7a`）、Android 版本 / API 级别及实机复测结果（通用改动标明「全机型通用（Android 5.0+）」）。
  - **解决方式**：清晰说明根因与关键技术方案。

## 2. 正式发版流程

1. 确保功能改动提交在 `main` 上已通过 `.github/workflows/build.yml` 全部检查（原生 C/C++ 回归、单元测试、Lint、全 ABI 构建、API 21/22/23/31 模拟器兼容测试）。
2. 在 [`app/build.gradle.kts`](app/build.gradle.kts) 中按日期版本号规范更新 `versionName` 与 `versionCode`：
   - `versionName` 采用 `YYYY.MM.DD`（如 `"2026.12.29"`），当天热修依次追加序号（如 `"2026.12.29.2"`）；
   - `versionCode` 采用 9 位 `YYYYMMDDN`（当天第 `N` 次发版，如 `202612291`、当天热修 `202612292`）。
3. 在 [`CHANGELOG.md`](CHANGELOG.md) 顶部按上述模板写入 `## 2026.12.29`（热修为 `## 2026.12.29.2`）中文段落，可用以下命令本地预检提取结果：
   ```bash
   python3 tools/extract_changelog.py CHANGELOG.md 2026.12.29 202612291
   ```
4. 以 **`release: 2026.12.29`**（格式 `release: <versionName>`）作为 commit message 提交并推送到 `main`。
5. **切勿手动提前创建或推送 `v2026.12.29`（`v<versionName>`）Tag**：
   - 推送 `release: <versionName>` 到 `main` 会先触发 `build.yml`；
   - `build.yml` 全绿通过后会自动触发 [`.github/workflows/release.yml`](.github/workflows/release.yml)，由工作流调用 [`tools/extract_changelog.py`](tools/extract_changelog.py) 自动读取 `CHANGELOG.md` 对应中文段落、完成正式签名与证书指纹校验、生成 `SHA-256`、自动创建 `v<versionName>` Tag 并发布挂载 `LiteCast.apk` 的 GitHub Release。
   - 如果提前手动推送了 `v<versionName>` Tag，`release.yml` 会因检测到 Tag 已存在而主动中止。

## 3. 代码与测试边界提醒

- **兼容性与 Lint**：项目 `minSdk = 21`、`targetSdk = 37`，开启了 `app/lint-baseline.xml`（任何新增 Lint 错误都会导致 CI 失败，尤其注意 `NewApi`、`UnusedResources`、`QueryPermissionsNeeded`）。
- **崩溃安全页**：`DiagnosticActivity` 仅允许使用 Android 平台原生 View，禁止引入 Compose、绑定 `AirPlayService` 或加载 Native 库，确保崩溃恢复模式与 `LegacyStartupTest` 正常工作。
- **签名一致性**：正式 Release 包必须由 GitHub Actions 使用仓库密钥签名，确保已装正式版电视用户可直接覆盖升级并保留设置。
