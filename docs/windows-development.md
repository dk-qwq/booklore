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

编辑 `local/windows-dev/application-windows.properties`，填入数据库账号和密码。个人笔记、脚本和密钥留在 `local/windows-dev/`。摘要和问答都需要 `DEEPSEEK_API_KEY`。即使使用本地 Ollama 生成向量，自动索引也会分批把整本书的正文和各层摘要发给 DeepSeek，问答时还会发送问题和检索到的片段。请先确认允许发送的书籍范围。

首次索引前，在仓库根目录安装 Python 切分器依赖。

```powershell
python -m venv .\local\rag-splitter-venv
.\local\rag-splitter-venv\Scripts\python.exe -m pip install -r .\scripts\rag-splitter\requirements.txt
```

默认路径相对于后端工作目录 `booklore-api`。从其他目录启动时，在本地配置中将 `RAG_SPLITTER_PYTHON` 和 `RAG_SPLITTER_SCRIPT` 分别设为虚拟环境的 `Scripts/python.exe` 和仓库中 `scripts/rag-splitter/worker.py` 的绝对路径，使用正斜杠。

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
- **本机**　执行下方命令。示例配置连接本机 Qdrant `6333` 和 Ollama `11434`。使用 Ollama 时确保服务已启动。通过 SSH 转发时将 `OLLAMA_BASE_URL` 设为 `http://127.0.0.1:21434`。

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

Windows 下的 `bootRun` 默认关闭字符画横幅。Gradle 默认使用普通日志模式。后端运行期间窗口 B 会持续占用，即使进度条显示 80% 也可能已经启动成功。另开 PowerShell 执行 `(Invoke-RestMethod 'http://localhost:6061/api/v1/healthcheck').data.status`，返回 `UP` 表示后端已就绪。示例使用本地配置中的 6061 端口，未配置时默认为 6060。

**窗口 C**　运行 `.\local\windows-dev\start-ui.ps1`。没有本地脚本时执行以下命令。

```powershell
$proxy = (Resolve-Path '.\local\windows-dev\proxy.conf.json').Path
Set-Location .\booklore-ui
npm.cmd run start -- --host localhost --port 4200 --build-target 'booklore:build:production,development' --proxy-config $proxy
```

## 验收与关闭

另开 PowerShell 运行 `.\scripts\watch-rag.ps1` 查看本轮索引、每本书的分块进度和重试次数，按 `Ctrl+C` 只退出监控。已有配置需在本地 properties 中加上 `RAG_PROGRESS_FILE=../local/windows-dev/rag-progress.json` 并在下次启动后端时生效。快照只用于显示进度。

摘要阶段示例 `SUMMARY level=2 groups=[3,5,6,7] completed=3/12` 表示第 2 层共 12 组，已完成 3 组，当前正在处理第 3、5、6、7 组。组号从 1 开始，直接带入下一层的单个尾块不计入请求数。同层请求可以乱序完成，按原文顺序汇总后再进入下一层。所有层结束后显示 `EMBEDDING`，速度和本书剩余时间按最近约 2 分钟的写入进度估算。旧后端缺少向量化开始时间时，脚本从首次观察的快照开始采样，等分块数增加后再显示估算值。

后端默认最多并发 4 个 DeepSeek 摘要请求，所有书共享此上限。在本地 properties 中设置 `RAG_SUMMARY_CONCURRENCY=2` 可降至 2，设为 1 可串行处理，重启后端生效。需要更频繁地查看进度时可运行 `.\scripts\watch-rag.ps1 -IntervalSeconds 2`。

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

要一起验证 Python 切分器、Java 与 Python 的交互和阅读器引用定位，运行 `.\scripts\test-rag-splitter.ps1 all`。脚本会关闭真实模型和真实 Qdrant 测试。
