# BookLore Windows 开发指南

在仓库根目录打开 PowerShell。首次运行需要 JDK 25、Node.js 24 和 MariaDB 开发库 `booklore_dev`（端口 `3366`）。已有配置可直接看[日常启动](#start)。

## 首次配置

安装前端依赖，复制[后端配置](examples/windows-dev/application-windows.properties.example)和[前端代理](examples/windows-dev/proxy.conf.json.example)。已有文件会保留。

```powershell
npm.cmd --prefix .\booklore-ui ci
$dev = '.\local\windows-dev'
New-Item -ItemType Directory -Force -Path $dev, '.\shared\data', '.\shared\bookdrop' | Out-Null
foreach ($name in 'application-windows.properties', 'proxy.conf.json') {
    $target = Join-Path $dev $name
    if (-not (Test-Path -LiteralPath $target)) {
        Copy-Item -LiteralPath ".\docs\examples\windows-dev\$name.example" -Destination $target
    }
}
```

编辑 `local/windows-dev/application-windows.properties`，填入数据库账号和密码。个人笔记、脚本和密钥留在 `local/windows-dev/`。书库问答需要 `DEEPSEEK_API_KEY`，问题和检索到的片段会发送给 DeepSeek。

用 `spring.profiles.active` 选择一个模型。切换前检查同名环境变量 `SPRING_PROFILES_ACTIVE`，切换后重启后端并等待重新索引。

| Profile | 模型 | 维度 | Qdrant 集合 |
| --- | --- | ---: | --- |
| [ollama](../booklore-api/src/main/resources/application-ollama.yaml)（默认） | `qwen3-embedding:0.6b` | 1024 | `book_chunks_qwen3_v1` |
| [gemini](../booklore-api/src/main/resources/application-gemini.yaml) | `gemini-embedding-2` | 768 | `book_chunks_gemini_v2` |

本机 Ollama 首次执行 `ollama pull qwen3-embedding:0.6b`。Gemini 需要 `GOOGLE_API_KEY`，建索引时会将书籍片段发给 Google。

<a id="single-book"></a>
### 单书验证与全库同步

**启动后端前检查 `RAG_ONLY_BOOK_FILE_ID`。** 启动后会自动同步 EPUB，随后定时同步。

- 首次导入可保留示例值 `-1`。验证一本书时，改成对应的 `book_file.id` 并重启后端。
- 该设置只限制索引和清理，查询仍按书库权限执行。确认要同步全库后，再移除配置和同名环境变量并重启。

<a id="start"></a>
## 日常启动

**窗口 A**　按部署方式启动依赖。

- **腾讯云**　执行 `wslc start booklore-dev-db`，完成 [SSH 转发与就绪检查](qdrant-ubuntu.md#tunnel) 后进入窗口 B。转发端口为 Qdrant `16333`、Ollama `21434`。
- **本机**　执行下方命令。示例配置连接本机 Qdrant `6333` 和 Ollama `11434`。使用 Ollama 时确保服务已启动，并保留示例中的地址，否则 Profile 默认连接 `21434`。

```powershell
wslc start booklore-dev-db
wslc start booklore-qdrant
```

**窗口 B**　运行 `.\local\windows-dev\start-api.ps1`。没有本地脚本时执行以下命令。

```powershell
$configUri = ([uri](Resolve-Path '.\local\windows-dev\application-windows.properties').Path).AbsoluteUri
Set-Location .\booklore-api
.\gradlew.bat bootRun "--args=--spring.config.additional-location=$configUri"
```

**窗口 C**　运行 `.\local\windows-dev\start-ui.ps1`。没有本地脚本时执行以下命令。

```powershell
$proxy = (Resolve-Path '.\local\windows-dev\proxy.conf.json').Path
Set-Location .\booklore-ui
npm.cmd run start -- --host localhost --port 4200 --build-target 'booklore:build:production,development' --proxy-config $proxy
```

## 验收与关闭

另开 PowerShell 运行 `.\scripts\watch-rag.ps1` 查看本轮索引、每本书的分块进度和重试次数，按 `Ctrl+C` 只退出监控。已有配置需在本地 properties 中加上 `RAG_PROGRESS_FILE=../local/windows-dev/rag-progress.json` 并在下次启动后端时生效。快照只用于显示进度。

回到窗口 A，通过前端代理检查后端，预期输出 `UP`。

```powershell
(Invoke-RestMethod 'http://localhost:4200/api/v1/healthcheck').data.status
```

打开 [BookLore](http://localhost:4200)。验证问答时，等目标文件索引状态为 `READY`，用书中内容提问，点击引用确认章节和原文高亮。

关闭时依次在窗口 C、B 按 `Ctrl+C`，再在窗口 A 停止本次启动的容器。腾讯云模式只停本地数据库，最后在隧道窗口按 `Ctrl+C`。

```powershell
# 仅本机模式
wslc stop booklore-qdrant
wslc stop booklore-dev-db
```

## 修改 RAG 代码后再运行

保持 `RUN_LOCAL_QDRANT_TESTS` 和 `RUN_LIVE_BOOKLORE_RAG` 未设置，从仓库根目录运行离线测试。

```powershell
.\booklore-api\gradlew.bat -p .\booklore-api test --tests 'org.booklore.service.rag.*' -x jacocoTestReport
```
