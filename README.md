# NekoBox + Tsubasa

支持 Tsubasa 协议的 NekoBox（Android）。除原有 sing-box 协议节点（SOCKS、HTTP(S)、Shadowsocks、VMess、Trojan、VLESS、TUIC、Hysteria 1/2、WireGuard 等）外，可直接导入、连接 Tsubasa 节点，与其他节点同列管理。

## 下载

到 [Releases](https://github.com/3915610/nekobox-tsubasa/releases) 下载 APK（arm64-v8a）。

**签名说明**：本项目自签名，与官方版签名不同，无法覆盖安装官方版。先在官方版导出备份，卸载官方版，安装本版后导入备份恢复。本项目各版本签名一致，可直接覆盖升级。

## Tsubasa 节点用法

粘贴导入官方导入链接：

```
tsubasa://import/v1/<base64url 编码的 JSON>
```

JSON 字段示例（占位符）：

```json
{
  "v": 1,
  "name": "节点名称",
  "servers": ["example.com:15300"],
  "password": "your-password",
  "fec": true,
  "obfs": false,
  "paths": 4
}
```

也可手动新建 Tsubasa 节点，填服务器、端口、密码及 FEC / Obfs / Paths（1–16）。

## 功能

- Tsubasa 全流量 VPN 隧道（独立引擎进程）
- 通知栏速率与累计流量、节点列表流量统计
- 底部延迟测试（已连接状态）
- 本地混合代理 `127.0.0.1:2080`（SOCKS5 / HTTP，流量经 Tsubasa 隧道）
- 分应用代理
- geosite / geoip 规则集随包内置，首次启动自动补齐

## 已知限制

Tsubasa 节点全流量走隧道，不进 sing-box 出站链：

- 不支持链式代理、选择器与 sing-box 路由分流
- 无直连速率显示
- 不支持 TCP ping；分组 URL 测试对 Tsubasa 节点报错，用底部延迟测试
- 本地 2080 代理不支持 UDP ASSOCIATE
- Clash API 流量页不含 Tsubasa 流量

## 构建

GitHub Actions：push 到 `main` 或手动触发 `build` workflow，产物 arm64 release APK（artifact `nekobox-arm64`，未签名）。

本地（JDK 17 + Android SDK）：`./gradlew :app:assembleOssRelease`。构建前需用 `tools/fixelf.py` 修复 `app/libs/tsubasa-engine.aar` 内引擎 `.so` 的 ELF 哈希，workflow 已自动执行。

## 许可证

GPL-3.0；Tsubasa 引擎为 PolyForm Noncommercial，商用需原作者授权。

## 反馈

提 [Issue](https://github.com/3915610/nekobox-tsubasa/issues)。
