# 发布说明与检查清单

公开版本使用 `vMAJOR.MINOR.PATCH` Git tag，预发布可用 `vMAJOR.MINOR.PATCH-rc.1`。版本号以 tag 为唯一来源；当前没有 Python 包元数据版本字段。推送符合格式的 tag 后，[Release workflow](.github/workflows/release.yml) 会在 Python 3.10 和 3.14 上运行测试，打包 Git 受控源码，生成 SHA-256 校验和，并创建 GitHub Release。

## 发布前检查

- [ ] 目标 tag 对应准备发布的提交，Python 3.10/3.14 CI 矩阵全部通过。
- [ ] 已运行 `python -m compileall -q .` 和 `python -m pytest -q`。
- [ ] `git ls-files` 中没有 `research_private/`、`bilibili_output/`、`output/`、`.sessdata`、Cookie、API key、模型权重或其他私有产物。
- [ ] 已确定并提交适用的 `LICENSE`；如需保留第三方声明，已提交 `NOTICE`。当前仓库尚未包含这两个文件，首个开源版本前需要由维护者完成许可证选择。Release workflow 会在测试 job 开始前要求非空 `LICENSE`，缺失时停止发布。
- [ ] README 的安装、运行和已知限制与本版本一致，变更说明使用下面的模板。

## 发布资产

workflow 上传两个文件：

- `bilibili-analyzer-vX.Y.Z.tar.gz`：由 tag 对应 Git tree 生成的源码归档。
- `bilibili-analyzer-vX.Y.Z.tar.gz.sha256`：归档的 SHA-256 校验和。

归档采用 `.gitattributes` 的 `export-ignore`，并再次检查归档路径，拒绝 `research_private/`、`bilibili_output/`、`output/`、凭证文件和常见模型权重。只读取 Git 受控文件，不读取工作目录里的忽略文件。自动附带的 GitHub Source code 下载链接也由 Git tree 生成，因此私有数据和凭证仍不得提交到 Git 历史。

workflow 只响应 `v*` tag push。普通分支 push、pull request 和手动 dispatch 都不会触发发布。预发布 tag 会创建标有 Pre-release 的版本；它不会创建 tag，也不会覆盖已有 Release。

下载归档与校验文件后，在同一目录验证：

```bash
sha256sum -c bilibili-analyzer-vX.Y.Z.tar.gz.sha256
```

Windows PowerShell 可运行 `Get-FileHash .\bilibili-analyzer-vX.Y.Z.tar.gz -Algorithm SHA256`，将结果与 `.sha256` 中的值核对。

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
