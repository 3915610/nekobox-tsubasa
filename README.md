# NekoBox + Tsubasa

NekoBox + Tsubasa 是 NekoBox 的 Android 分支，原生支持 Tsubasa 协议，让 Tsubasa 与 sing-box 节点在同一列表中管理、在同一界面切换。

- **节点管理**：Tsubasa 节点可通过链接导入或手动添加，与 SOCKS、HTTP(S)、Shadowsocks、VMess、Trojan、VLESS、TUIC、Hysteria 1/2、WireGuard 等节点并列使用。
- **高丢包线路**：Tsubasa 是为高丢包线路设计的 UDP 隧道协议，支持 FEC 前向纠错、1–16 条路径及 obfs 混淆。
- **流量接入**：独立引擎进程提供 Tsubasa 全流量 VPN 隧道，与 sing-box 核心隔离；支持分应用代理，也可通过本地 SOCKS5 / HTTP 代理接入。
- **连接状态**：通知栏显示实时速率与累计流量，节点列表提供各节点的流量统计；连接后可在界面底部测试延迟。

## 下载与安装

从 [GitHub Releases](https://github.com/3915610/nekobox-tsubasa/releases) 下载 APK。当前版本为 **`v1.4.2-tsubasa.13`**（`versionCode 248`），包名为 `moe.nb4a`，仅支持 `arm64-v8a`。`geosite` / `geoip` 规则集随包内置，首次启动时自动补齐。

> **不要用 247 版大段跳跃**：247 引擎残留 64 端口校验，填大段（如 `30000-50000`）会被引擎层拒绝。248 已修复，用大段请装 248 或更新版本。

**从官方版迁移**：本项目采用自签名，与官方版签名不同，不能覆盖安装。备份格式兼容，请按以下顺序迁移：

1. 在官方版中导出备份，确认备份文件已保存。
2. 卸载官方版，再安装本项目的 APK。
3. 在本版中导入备份，恢复配置。

**从本项目旧版本升级**：本项目各版本签名一致，可直接覆盖安装，无需卸载。

## 快速开始

1. **添加节点**：粘贴格式为 `tsubasa://import/v1/<base64url 编码的 JSON>` 的完整链接导入；也可手动新建 Tsubasa 节点，填写服务器、端口、密码以及 FEC、Obfs、Paths 参数。
2. **建立连接**：在节点列表中选中该 Tsubasa 节点，启动 VPN 连接。
3. **检查连接**：连接建立后，使用界面底部的延迟测试检查当前节点，在通知栏查看速率与累计流量。

### 导入参数

链接中 `/v1/` 后的部分是经 Base64URL 编码的 JSON。下例为**编码前**的内容；示例值不代表默认值。

~~~json
{
  "v": 1,
  "name": "示例节点",
  "servers": ["example.com:15300"],
  "password": "<节点密码>",
  "fec": true,
  "obfs": false,
  "paths": 4,
  "portRange": "30000-50000",
  "portHopSeconds": 30
}
~~~

| 字段 | 类型 | 默认值 | 说明 |
| --- | --- | --- | --- |
| `v` | 整数 | — | 导入格式版本；本文所述 v1 格式填写 `1` |
| `name` | 字符串 | — | 节点显示名称 |
| `servers` | 字符串数组 | — | 服务器地址列表，每项格式为 `host:port` |
| `password` | 字符串 | — | 节点连接密码 |
| `fec` | 布尔值 | — | 是否启用 FEC 前向纠错 |
| `obfs` | 布尔值 | — | 是否启用混淆 |
| `paths` | 整数 | — | 路径数，取值范围为 `1`–`16` |
| `portRange` | 字符串 | 空 | 端口跳跃段，格式 `起-止`，如 `30000-50000`；留空不配置段 |
| `portHopSeconds` | 整数 | `0` | 跳跃间隔（秒），`0` 关闭，启用时最小 `5` |

“—”表示未说明默认值，不表示该字段可以省略。`servers` 首项也可写成 `host:起-止` 内联端口段；顶层 `portRange` / `portHopSeconds` 优先。

### 端口跳跃

Tsubasa 节点编辑页可设置端口跳跃（类似 Hysteria2）：客户端每隔固定秒数把新会话的握手目的端口推进到端口段内的下一个端口，旧会话排空、已有数据流不断。

- `Port Range`：端口段，格式 `起-止`。小段如 `15300-15307`；大段如 `30000-50000`（服务器端口保持入口端口，如 `15300`，服务端单口监听并用 iptables REDIRECT 把整段 UDP 映射到入口端口）。也可直接在服务器端口字段填整段，保存时自动拆分；清空 `Port Range` 关闭已配置的段。
- `Port Hop Seconds`：跳跃间隔（秒），`0` 为关闭，启用时最小 `5`。

大段示例：服务器端口填入口端口（如 `15300`），`Port Range` 填 `30000-50000`，`Port Hop Seconds` 填 `30`；服务端须单口监听入口并用 iptables REDIRECT 把整段 UDP 映射到入口（见下方服务端部署）。大段需 248 或更新版本，247 不可用。

### 服务端部署

服务端用 [3915610/tsubasa](https://github.com/3915610/tsubasa) 的一键部署：默认随机选一个固定 UDP 端口单口监听（重复运行复用，不开跳跃）；需要端口跳跃时显式传 `--range` 自定义范围，如 `--range 30000-50000`。命令与参数见该仓库 README「一键部署（服务端）」章节。装完按终端输出填写节点并保存密码。

### 日志与排查

- 查连接或网速问题时，把日志级别选为 **debug** 再重连；选 `none` 时日志页为空白。
- 引擎日志会透传到日志页并脱敏：IP、域名、密码与链接打码，`loss` / `rtt` / `fec` / `path` 等数值保留，可据此判断丢包。
- 配置日志行会打印实际生效的 `portRange` 与 `portHopSeconds`；跳跃开启时日志有 `port hop` 行，可确认是否真的在跳。
- 服务端重启等场景下，客户端 silent 检测会触发重连；248 起恢复会话不继承旧 FEC/rate 状态并重发 keepalive/Tell，以降低握手成功后数据面仍未恢复的风险。

### 本地代理

连接 Tsubasa 节点后，可将应用的 SOCKS5 或 HTTP 代理设为 `127.0.0.1:2080`。两种协议共用同一端口，经该代理接入的流量通过 Tsubasa 隧道出站。

## 已知限制

Tsubasa 节点是**全流量隧道**：连上后，进入 VPN 的流量全部经过 Tsubasa 隧道出站。它与 sing-box 共享节点管理界面，但不进入 sing-box 出站链，因此 **sing-box 的规则分流和链式代理对 Tsubasa 节点不起作用**，无法按域名/IP 把流量分到直连或其他节点。**分应用代理有用**：它在系统层面控制哪些应用走 VPN，未选中的应用直连，不受上述限制影响。

| 范围 | 行为与替代方式 |
| --- | --- |
| 出站与路由 | Tsubasa 节点不进入 sing-box 出站链，不能用于链式代理、选择器或 sing-box 规则分流。需要分流时改用 sing-box 节点，或用分应用代理按应用划分。 |
| 流量统计 | 不显示直连速率，Clash API 流量页也不包含 Tsubasa 流量。请在通知栏查看隧道速率与累计流量，在节点列表查看节点统计。 |
| 延迟测试 | Tsubasa 节点不支持 TCP ping，分组 URL 测试对这类节点会报错。请先连接节点，再使用界面底部的延迟测试。 |
| 本地代理 | 隧道本身基于 UDP，但本地 `2080` 端口的 SOCKS5 接口不支持 `UDP ASSOCIATE`。 |
| 端口跳跃 | 入口端口被封时新客户端冷启动无法获知端口段；丢包/限速针对整个 IP 或整段 UDP 时跳跃无帮助；fake-TCP 不适用跳跃；大段 REDIRECT 会截走段内其他 UDP 服务，选段须避开。 |

## 构建

**GitHub Actions**：推送到 `main` 或手动触发 `build` 工作流。工作流自动执行 ELF 修复，随后生成 `arm64-v8a` release APK。构建产物名为 `nekobox-arm64`，其中的 APK **未签名**。

**本地构建**：准备 JDK 17 和 Android SDK。构建前，先使用 `tools/fixelf.py` 修复 `app/libs/tsubasa-engine.aar` 中引擎 `.so` 的 ELF 哈希，以处理两个 Go 运行时共存时的符号重定位问题。修复后在仓库根目录执行：

~~~sh
./gradlew :app:assembleOssRelease
~~~

## 反馈

请通过 [GitHub Issues](https://github.com/3915610/nekobox-tsubasa/issues) 反馈问题。报告连接或导入问题时，请勿附上真实节点地址、密码或完整导入链接。

## 许可证

本项目采用 GPL-3.0；Tsubasa 引擎采用 PolyForm Noncommercial，商用需取得原作者授权。
