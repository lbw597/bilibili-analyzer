# 发布说明与检查清单

公开版本使用 `vMAJOR.MINOR.PATCH` Git tag，预发布可用 `vMAJOR.MINOR.PATCH-rc.1`。Android 标签还必须与 `android/app/build.gradle.kts` 的 `versionName` 一致；当前 Android 版本是 `v0.1.0-alpha02`（version code 2）。推送准备好的 tag 后，[Release workflow](.github/workflows/release.yml) 会先验证 Python 3.10/3.14 和 Android 测试，通过后使用 GitHub Actions Secrets 中的固定签名密钥构建并验签 Android APK/AAB，再创建 GitHub Release。包含连字符的标签自动标记为预发布。

原创项目源码使用 **Apache License 2.0**，见根目录 `LICENSE`。项目许可证不改变第三方依赖、模型权重和研究数据集各自的授权。

## 发布前检查

- [ ] 目标 tag 对应准备发布的提交，Python 3.10/3.14 CI 矩阵全部通过。
- [ ] 已运行 `python -m compileall -q .` 和 `python -m pytest -q`。
- [ ] `git ls-files` 中没有 `research_private/`、`bilibili_output/`、`output/`、`.sessdata`、Cookie、API key、模型权重或其他私有产物。
- [ ] 根目录 `LICENSE` 与 Apache-2.0 项目许可证说明一致；模型权重和研究数据集没有混入项目归档。
- [ ] Android Release 使用维护者备份的既有 JKS/key alias；GitHub Actions Secrets 已配置，keystore、`.env.release` 和密码均未提交。
- [ ] 标签与 Android `versionName` 一致，目标分支 Python CI 与 Android 测试通过。
- [ ] README 的安装、运行和已知限制与本版本一致，变更说明使用下面的模板。

## 发布资产

workflow 上传源码和 Android 共四个文件：

- `bilibili-analyzer-vX.Y.Z.tar.gz`：由 tag 对应 Git tree 生成的源码归档。
- `bilibili-analyzer-vX.Y.Z-android.apk`：使用固定 JKS 签名的 Android 安装包。
- `bilibili-analyzer-vX.Y.Z-android.aab`：使用相同 JKS 签名的商店发布 Bundle。
- `SHA256SUMS.txt`：上述三个发布文件的 SHA-256 校验和。

归档采用 `.gitattributes` 的 `export-ignore`，并再次检查归档路径，拒绝 `research_private/`、`bilibili_output/`、`output/`、凭证文件和常见模型权重。只读取 Git 受控文件，不读取工作目录里的忽略文件。自动附带的 GitHub Source code 下载链接也由 Git tree 生成，因此私有数据和凭证仍不得提交到 Git 历史。

workflow 只响应 `v*` tag push。普通分支 push、pull request 和手动 dispatch 都不会触发发布。预发布 tag 会创建标有 Pre-release 的版本；它不会创建 tag，也不会覆盖已有 Release。

### GitHub Actions 签名密钥

仓库现有发布密钥为 `android/bilibili-analyzer-release.jks`，本机口令配置在忽略的 `android/.env.release`。创建 Release 前，从仓库根目录运行同步脚本。脚本用 GitHub CLI 的标准输入写入 Actions Secrets，不将密钥值作为命令参数或显示到终端：

```powershell
gh auth status
.\android\sync-release-secrets.ps1
gh secret list --repo lbw597/bilibili-analyzer
```

脚本只设置 `ANDROID_RELEASE_KEYSTORE_BASE64`、`ANDROID_RELEASE_STORE_PASSWORD`、`ANDROID_RELEASE_KEY_ALIAS` 和 `ANDROID_RELEASE_KEY_PASSWORD`。构建时 keystore 只在 runner 临时目录出现；Gradle 配置通过环境变量读取口令。所有后续 Android 更新必须继续使用同一 JKS/key alias，否则既有安装包不能更新到新签名版本。请在独立的受控位置备份 JKS 和口令。

Tag 不会由工作流自动创建；先在准备发布的分支上审查版本和构建，再推送与 Android `versionName` 相符的标签：

```powershell
git tag v0.1.0-alpha02
git push origin v0.1.0-alpha02
```

推送后工作流才会生成签名包并将 APK/AAB 上传到 GitHub Release。

下载归档与校验文件后，在同一目录验证：

```bash
sha256sum -c SHA256SUMS.txt
```

Windows PowerShell 可对下载的 APK、AAB 和源码归档分别运行 `Get-FileHash <文件路径> -Algorithm SHA256`，与 `SHA256SUMS.txt` 对应条目核对。

## 发布说明模板

将下列内容复制到 Release 说明，并替换占位内容：

````markdown
## 变更

- [本版本的具体功能或修复]

## 兼容性与安装

- Python：3.10+
- 安装：`pip install -r requirements.txt`
- 研究功能的可选依赖见对应的 `requirements-research-*.txt`；其中 CEmotion 使用独立 Python 3.9 环境。

## 已知限制

- [影响使用的限制，以及是否需要迁移既有输出]

## 验证

- [填写实际通过的测试，不将未运行项目写为通过]

下载归档和同名 `.sha256` 文件后运行：

```bash
sha256sum -c bilibili-analyzer-vX.Y.Z.tar.gz.sha256
```

发布资产不含研究私有数据、运行输出、凭证或模型权重。
````
