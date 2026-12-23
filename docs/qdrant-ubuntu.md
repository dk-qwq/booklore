# Ubuntu 上的 Qdrant 与 Ollama

适用于 Ubuntu 24.04 x86_64，服务器已安装 Ollama。新服务器先看[首次安装 Qdrant](#install)。Qdrant 未启用认证，两个服务都只监听回环地址，无需开放公网端口。

<a id="tunnel"></a>
## 日常启动

在 Windows PowerShell 中替换 SSH 主机，运行后保持窗口打开。

```powershell
$server = 'ubuntu@your-server'
ssh -N -o ExitOnForwardFailure=yes -o ServerAliveInterval=30 -L 127.0.0.1:16333:127.0.0.1:6333 -L 127.0.0.1:21434:127.0.0.1:11434 $server
```

另开 PowerShell 检查 Qdrant 和 Ollama，预期分别输出 `200` 和 `1024`。

```powershell
(Invoke-WebRequest 'http://127.0.0.1:16333/readyz' -UseBasicParsing).StatusCode
$body = @{ model = 'qwen3-embedding:0.6b'; input = @('BookLore test') } | ConvertTo-Json
$r = Invoke-RestMethod -Method Post -Uri 'http://127.0.0.1:21434/api/embed' -ContentType 'application/json' -Body $body
$r.embeddings[0].Count
```

首次连接时，在 `local/windows-dev/application-windows.properties` 中设置以下值。更换 Qdrant 地址不会迁移原有向量。

```properties
spring.profiles.active=ollama
QDRANT_URL=http://127.0.0.1:16333
QDRANT_API_KEY=
OLLAMA_BASE_URL=http://127.0.0.1:21434
```

启动前检查[单书索引范围](windows-development.md#single-book)，再按 [Windows 指南](windows-development.md#start) 启动本地 MariaDB、后端和前端。退出时先停应用，再在隧道窗口按 `Ctrl+C`。服务器上的服务会继续运行。

<a id="install"></a>
## 首次安装 Qdrant

<details>
<summary>展开 Ubuntu 安装步骤（4 核、4 GB 内存）</summary>

用 `ssh ubuntu@your-server` 登录，以下命令在 Ubuntu Bash 中执行。已有 Qdrant 或数据目录时先检查备份，避免覆盖配置。

```bash
uname -m
ollama list
ss -lnt | grep -E ':(6333|6334|11434) '
```

确认架构为 `x86_64`、端口 6333 和 6334 空闲。缺少模型时执行 `ollama pull qwen3-embedding:0.6b`。

### 下载并校验

使用 [Qdrant v1.21.0](https://github.com/qdrant/qdrant/releases/tag/v1.21.0) 的 x86_64 musl 包。确认校验输出 `OK` 且版本为 `1.21.0` 后再继续。

```bash
mkdir -p ~/qdrant-work
cd ~/qdrant-work
wget -c -O qdrant.tar.gz https://github.com/qdrant/qdrant/releases/download/v1.21.0/qdrant-x86_64-unknown-linux-musl.tar.gz &&
echo '3d31e85e54cf6e461680dafdbe7d45ac6e16635ba6e7fa721e1b65c707d03e69  qdrant.tar.gz' | sha256sum -c - &&
tar -xzf qdrant.tar.gz qdrant &&
sudo install -m 755 qdrant /usr/local/bin/qdrant &&
/usr/local/bin/qdrant --version
```

### 配置系统服务

以下命令创建专用账号和数据目录。两个 `tee` 命令会覆盖对应配置文件。

```bash
sudo useradd --system --home-dir /var/lib/qdrant --shell /usr/sbin/nologin qdrant
sudo install -d -m 755 /etc/qdrant
sudo install -d -m 750 -o qdrant -g qdrant /var/lib/qdrant{,/storage,/snapshots}
```

```bash
sudo tee /etc/qdrant/config.yaml >/dev/null <<'EOF'
log_level: INFO
storage:
  storage_path: /var/lib/qdrant/storage
  snapshots_path: /var/lib/qdrant/snapshots
  on_disk_payload: true
  performance:
    max_search_threads: 2
  optimizers:
    max_optimization_threads: 1
  hnsw_index:
    max_indexing_threads: 2
service:
  host: 127.0.0.1
  http_port: 6333
  grpc_port: 6334
cluster:
  enabled: false
telemetry_disabled: true
EOF
```

```bash
sudo tee /etc/systemd/system/qdrant.service >/dev/null <<'EOF'
[Unit]
Description=Qdrant Vector Database
After=network.target

[Service]
User=qdrant
Group=qdrant
WorkingDirectory=/var/lib/qdrant
ExecStart=/usr/local/bin/qdrant --config-path /etc/qdrant/config.yaml
Restart=on-failure
RestartSec=5
LimitNOFILE=65536
NoNewPrivileges=true
PrivateTmp=true
ProtectHome=true
ProtectSystem=strict
ReadWritePaths=/var/lib/qdrant

[Install]
WantedBy=multi-user.target
EOF
sudo systemctl daemon-reload
sudo systemctl enable --now qdrant
ss -lnt | grep -E ':(6333|6334|11434) '
```

确认服务只监听回环地址，执行 `exit` 返回 Windows，按[日常启动](#tunnel) 验证连接。启动失败时在 Ubuntu 查看 `sudo journalctl -u qdrant -n 50 --no-pager`。

</details>
