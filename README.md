# BookLore · EPUB 书库问答

这是我基于 [BookLore](https://github.com/booklore-app/booklore) 开发的个人分支。BookLore 提供书库管理和在线阅读功能。我在此基础上加入了 EPUB 书库问答，可以在一个书库里跨书提问，点击回答中的引用回到阅读器核对原文。

## 我做了哪些工作

- **正文提取与分块**　按阅读顺序提取 EPUB 正文，用 Python 的 `semantic-text-splitter` 跨段切分。保留章节、段落和字符偏移，供阅读器定位。
- **递归摘要**　默认每 4 个相邻文本块生成一条摘要，再逐层合并到全书摘要。支持并发生成、失败重试和摘要缓存。
- **索引与同步**　用 Ollama 或 Gemini 将原文和各层摘要向量化，存入 Qdrant。后端启动时和运行期间定时同步 EPUB，支持查看进度和清理旧索引。
- **书库对话与引用**　在 Angular 书库页面加入对话面板。Spring Boot 后端按用户权限筛选检索结果，交给 DeepSeek 生成带引用的回答。点击引用可跳转到对应章节，摘要引用定位到所覆盖内容的起点。

## 从源码启动

以下命令在 Windows PowerShell 中执行，每个新窗口都从仓库根目录开始。需要 JDK 25、Node.js 24、Python、Docker 和已启动的 Ollama。已有 MariaDB 和 Qdrant 时可直接使用现有服务。

> **数据与费用**　即使用本地 Ollama 生成向量，索引时也会分批向 DeepSeek 发送整本 EPUB 的正文和各层摘要，问答时会发送问题和检索片段。模型调用可能产生费用。首次启动请保留 `RAG_ONLY_BOOK_FILE_ID=-1`，导入后再选择允许发送的书。

### 1. 准备本地服务

首次创建容器时，先将下面的密码占位符改为自己的开发库密码。

```powershell
docker run -d --name booklore-dev-db -p 127.0.0.1:3366:3306 -v booklore-db:/var/lib/mysql `
  -e MARIADB_DATABASE=booklore_dev -e MARIADB_USER=booklore_dev `
  -e MARIADB_PASSWORD='替换为开发库密码' -e MARIADB_RANDOM_ROOT_PASSWORD=1 mariadb:11.4
docker run -d --name booklore-qdrant -p 127.0.0.1:6333:6333 -v booklore-qdrant:/qdrant/storage qdrant/qdrant:v1.21.0
ollama pull qwen3-embedding:0.6b
```

以后容器停止后执行 `docker start booklore-dev-db booklore-qdrant` 即可。远程部署可参考 [Ubuntu 上的 Qdrant 与 Ollama](docs/qdrant-ubuntu.md)。

### 2. 安装依赖并配置

```powershell
npm.cmd --prefix .\booklore-ui ci
python -m venv .\local\rag-splitter-venv
.\local\rag-splitter-venv\Scripts\python.exe -m pip install -r .\scripts\rag-splitter\requirements.txt

$dev = '.\local\windows-dev'
New-Item -ItemType Directory -Force -Path $dev, '.\shared\data', '.\shared\bookdrop' | Out-Null
foreach ($name in 'application-windows.properties', 'proxy.conf.json') {
    $target = Join-Path $dev $name
    if (-not (Test-Path -LiteralPath $target)) {
        Copy-Item -LiteralPath ".\docs\examples\windows-dev\$name.example" -Destination $target
    }
}
```

编辑 `local/windows-dev/application-windows.properties`。按上述方式部署，只需填写 `spring.datasource.password` 和 `DEEPSEEK_API_KEY`。密钥留在本地，勿写入示例文件。

| 配置项 | 示例配置 |
| --- | --- |
| MariaDB | `127.0.0.1:3366`，数据库和用户名均为 `booklore_dev` |
| `QDRANT_URL` | `http://127.0.0.1:6333` |
| `spring.profiles.active` | 默认用 `ollama`。改用 `gemini` 时还需填写 `GOOGLE_API_KEY`，书籍片段会发往 Google |
| `OLLAMA_BASE_URL` | `http://127.0.0.1:11434` |
| `RAG_ONLY_BOOK_FILE_ID` | `-1` 暂不索引，指定 `book_file.id` 只同步该文件，移除该配置和同名环境变量后同步全库 |

### 3. 启动后端和前端

**窗口 A** 运行后端。

```powershell
$configUri = ([uri](Resolve-Path '.\local\windows-dev\application-windows.properties').Path).AbsoluteUri
Set-Location .\booklore-api
.\gradlew.bat bootRun "--args=--spring.config.additional-location=$configUri"
```

**窗口 B** 先执行第一行，返回 `UP` 后再运行其余命令启动前端。

```powershell
(Invoke-RestMethod 'http://localhost:6061/api/v1/healthcheck').data.status
$proxy = (Resolve-Path '.\local\windows-dev\proxy.conf.json').Path
Set-Location .\booklore-ui
npm.cmd run start -- --host localhost --port 4200 --build-target 'booklore:build:production,development' --proxy-config $proxy
```

### 4. 用一本书验证问答

1. 打开 [BookLore](http://localhost:4200)，完成初始设置，创建书库并导入一本 EPUB。
2. 在 MariaDB 的 `booklore_dev` 库执行 `SELECT id, file_name FROM book_file WHERE file_name LIKE '%.epub';`，找到目标文件的 `id`。
3. 把 `RAG_ONLY_BOOK_FILE_ID` 改为该文件的数字 ID，重启后端。另开窗口运行 `.\scripts\watch-rag.ps1` 查看摘要和向量化进度。
4. 在 `rag_index_state` 表中确认该文件的 `status` 为 `READY`。进入对应书库，点击 **书库对话**，提一个能在书中核对的问题，再点击回答中的引用检查跳转。

关闭时先在前端、后端窗口依次按 `Ctrl+C`，再用 `docker stop booklore-qdrant booklore-dev-db` 停止本次启动的容器。更多配置和测试命令见 [Windows 开发指南](docs/windows-development.md)。

## 许可证

Copyright 2024–2026 BookLore · [GNU AGPL v3.0](LICENSE)
