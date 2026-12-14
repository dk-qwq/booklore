# BookLore 本机开发流程

以下示例在 Windows PowerShell 中运行，仓库路径为 `D:\project\booklore`。JDK 25 后端和 Angular 前端在 Windows 上运行，两个开发数据库使用 WSLC。

本机的启动脚本、代理和数据库配置都放在 `local/windows-dev/`，该目录由 Git 忽略。新克隆的仓库可以直接使用下方的 Gradle 命令编译和测试后端。启动部分假定本机已有这些脚本和 WSLC 容器。

| 服务 | 本机实例 | 地址 |
| --- | --- | --- |
| MariaDB | `booklore-dev-db`，数据库 `booklore_dev` | `127.0.0.1:3366` |
| Qdrant | `booklore-qdrant`，数据卷 `booklore-qdrant-data` | REST `127.0.0.1:6333`，gRPC `127.0.0.1:6334` |
| BookLore 后端 | `start-api.ps1` | `http://127.0.0.1:6061` |
| BookLore 前端 | `start-ui.ps1` | `http://localhost:4200` |

## 本机配置

在 `local/windows-dev/application-windows.properties` 中保留已有的数据库和路径设置。需要调用模型时，填写相应密钥并重启后端。下面列出两个密钥占位符和客户端的默认配置。DeepSeek 地址要包含完整的 `/chat/completions` 路径。本机 Qdrant 未启用认证时，`QDRANT_API_KEY` 留空。

```properties
GOOGLE_API_KEY=YOUR_GOOGLE_API_KEY
DEEPSEEK_API_KEY=YOUR_DEEPSEEK_API_KEY
DEEPSEEK_MODEL=deepseek-flash
DEEPSEEK_BASE_URL=https://api.deepseek.com/chat/completions
QDRANT_URL=http://localhost:6333
QDRANT_COLLECTION=book_chunks_v1
QDRANT_API_KEY=
```

## 编译后端

在仓库根目录运行。脚本将 Windows PowerShell 5.1 的终端编码和 Java 输出编码设置为 UTF-8。`-CompileOnly` 仅编译后端主代码。日常启动会按需编译。

```powershell
Set-Location 'D:\project\booklore'
.\local\windows-dev\start-api.ps1 -CompileOnly
```

## 验证后端

使用 Gradle Wrapper 编译主代码和测试代码，然后运行 RAG 测试。默认无需模型密钥或数据库。DeepSeek 使用本机模拟 HTTP 服务，Gemini 使用模拟 SDK 响应。

```powershell
Set-Location 'D:\project\booklore\booklore-api'
.\gradlew.bat compileJava compileTestJava
.\gradlew.bat test --tests 'org.booklore.service.rag.*' -x jacocoTestReport
```

要验证真实 Qdrant 的分页、书库隔离和版本清理，先按下文启动 Qdrant。测试固定连接无需认证的 `http://localhost:6333`，使用随机命名的 `booklore_test_*` 集合并在结束时清理。用 `--rerun` 避免 Gradle 复用上次跳过集成测试的结果。

```powershell
Set-Location 'D:\project\booklore\booklore-api'
$previous = $env:RUN_LOCAL_QDRANT_TESTS
try {
    $env:RUN_LOCAL_QDRANT_TESTS = 'true'
    .\gradlew.bat test --rerun --tests 'org.booklore.service.rag.QdrantChunkStoreTest' -x jacocoTestReport
} finally {
    $env:RUN_LOCAL_QDRANT_TESTS = $previous
}
```

在 `booklore-api` 目录运行 `.\gradlew.bat test bootJar` 可执行后端全套测试并打包。测试报告位于 `build/reports/tests/test/index.html`。当前 RAG 启动逻辑只枚举 EPUB 文件，完整索引和问答流程尚未接通。

### Windows 全套测试的已知限制

在 Windows 11 上，以下用例在引入 RAG 前的 `01b34075` 也能复现失败。排查时请对照测试报告中的具体异常。

| 测试类 | 触发条件 |
| --- | --- |
| `FileMoveHelperTest` | 当前账户没有创建符号链接的权限 |
| `LibraryFileHelperTest` | 文件系统不支持创建目录时设置 POSIX 权限 |
| `FfprobeServiceTest` | 二进制文件名仅适配 Linux 和 macOS，Windows 上提前返回也会触发 Mockito 未使用桩的错误 |
| `BookFilePersistenceServiceTest` | 用例期望 `/library`，Windows 返回带盘符的绝对路径 |

## 启动

### WSLC 数据库

在一个 PowerShell 窗口启动已有的两个开发容器。

```powershell
Set-Location 'D:\project\booklore'
. .\local\windows-dev\use-utf8.ps1
wslc start booklore-dev-db
wslc start booklore-qdrant
wslc ps
```

确认 MariaDB 和 Qdrant 就绪。三条命令依次应输出 `True`、`200` 和 `True`。

```powershell
Test-NetConnection 127.0.0.1 -Port 3366 -InformationLevel Quiet
(Invoke-WebRequest 'http://127.0.0.1:6333/readyz' -UseBasicParsing).StatusCode
Test-NetConnection 127.0.0.1 -Port 6334 -InformationLevel Quiet
```

### 后端和前端

另开一个 PowerShell 窗口启动后端，让进程留在该窗口。

```powershell
Set-Location 'D:\project\booklore'
.\local\windows-dev\start-api.ps1
```

再开一个 PowerShell 窗口启动前端，然后打开 [BookLore 开发页面](http://localhost:4200)。

```powershell
Set-Location 'D:\project\booklore'
.\local\windows-dev\start-ui.ps1
```

## 验证 BookLore

在数据库窗口或其他空闲窗口检查后端，预期输出 `UP`。前端打开 `http://localhost:4200`，登录后查看开发书库。Qdrant 的 REST 和 gRPC 就绪检查在上面的数据库启动步骤执行。

```powershell
(Invoke-RestMethod 'http://127.0.0.1:6061/api/v1/healthcheck').data.status
```

## 关闭

先在前端窗口按 `Ctrl+C`，再在后端窗口按 `Ctrl+C`。若批处理要求确认，输入 `Y`。随后回到数据库窗口，按 Qdrant、MariaDB 的顺序停止这两个开发容器。

```powershell
wslc stop booklore-qdrant
wslc stop booklore-dev-db
wslc ps
```

当两个开发容器都已从运行列表消失，检查这套开发环境的五个端口。无输出表示端口都已释放。

```powershell
Get-NetTCPConnection -State Listen -LocalPort 4200,6061,6333,6334,3366 -ErrorAction SilentlyContinue
```
