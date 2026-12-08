<div align="center">

# PokeBridge · 戳一戳

**面向 AI 编程工作流的轻量级远程唤醒与双池派单桥接工具（Android + Windows）**

![Platform](https://img.shields.io/badge/Platform-Android-3DDC84?style=flat-square&logo=android&logoColor=white)
![Kotlin](https://img.shields.io/badge/Android-Kotlin-7F52FF?style=flat-square&logo=kotlin&logoColor=white)
![Python](https://img.shields.io/badge/PC%20Gateway-Python%203.9%2B-3776AB?style=flat-square&logo=python&logoColor=white)
![MinSDK](https://img.shields.io/badge/MinSDK-API%2026-0F766E?style=flat-square)
![License](https://img.shields.io/badge/License-MIT-2563EB?style=flat-square)

</div>

---

## 核心亮点

| 特性 | 实现细节与解决痛点 |
| :--- | :--- |
| **同轴棘轮防误触触发器** | 自定义 `ChronoTriggerView` Canvas 控件，外环旋开上膛后方可点击派发，5 秒无操作自动回锁；支持长按蓄力触发 `force=true` 强制重跑，并由 `HapticEngine` 驱动线性马达分阶触觉反馈。 |
| **三模式远程派单** | 支持 `Workspace`（自动匹配云盘目录最新施工单并做 SHA-256 去重）、`Lightweight`（独立轻量新会话）与 `Quick`（自定义 Prompt 即时直发）三种派单模式。 |
| **零依赖 Windows 监听网关** | `pc_listener/poke_listener.py` 仅使用 Python 3.9+ 标准库与 Win32 `ctypes` / UIA，无需 `pip install`；通过 HTTP `:9527` 接收指令，自动定位目标窗口、强制置顶、写入 Unicode 剪贴板并模拟热键提交。 |
| **后台快照监听与邮件回执** | 内置 `SnapshotMailerThread` 守护线程监控 `code_snapshot.txt` 哈希变更，任务完工后自动经 SMTP 推送结构化执行简报，支持按白名单目录打包附件回传。 |
| **系统级快捷入口** | 集成通知栏磁贴（`PokeTileService`）与桌面长按快捷方式（`shortcuts.xml`），无需打开主界面即可一键唤醒远程节点。 |
| **多端横竖屏适配** | 提供独立竖屏与横屏布局（`layout` / `layout-land`）及 Edge-to-Edge 适配，兼顾手机与平板操作。 |

---

## 界面预览

> 截图文件预留于 `docs/images/` 目录，待补充真机截图后即可自动渲染。

<div align="center">
<table>
  <tr>
    <td align="center">
      <img src="docs/images/01-main-trigger.png" width="240" alt="主界面与同轴棘轮触发器" /><br />
      <sub><b>主界面 · 同轴棘轮触发器</b></sub>
    </td>
    <td align="center">
      <img src="docs/images/02-dispatch-modes.png" width="240" alt="三模式切换与项目选择" /><br />
      <sub><b>模式切换 · 项目与任务预览</b></sub>
    </td>
    <td align="center">
      <img src="docs/images/03-calibration-drawer.png" width="240" alt="节点校准与邮件布防抽屉" /><br />
      <sub><b>节点校准 · 令牌与邮件布防</b></sub>
    </td>
  </tr>
</table>
</div>

---

## 技术架构与核心原理

Android 端通过 Tailscale 或局域网向 Windows 监听网关发起携带 `X-Poke-Token` 的 HTTP 请求；PC 网关校验鉴权与任务哈希后，利用 Win32 API 唤醒目标桌面端并注入指令，随后由后台线程监听产物快照并回传状态。

```mermaid
flowchart LR
    subgraph Android["Android 客户端 (Kotlin / ViewBinding)"]
        UI["MainActivity / ChronoTriggerView\n+ HapticEngine"]
        Tile["PokeTileService\n(Quick Settings Tile)"]
        Store["ConfigStore\n(SharedPreferences)"]
        Client["PokeClient\n(OkHttp + Coroutines)"]
        UI --> Client
        Tile --> Client
        Store -.读写配置.-> UI
        Store -.读写配置.-> Tile
    end

    subgraph PC["Windows 监听网关 (Python 3.9+ stdlib + ctypes)"]
        HTTP["PokeHTTPServer :9527\n(/health /preview /poke /snapshot /mail_state)"]
        Task["任务解析与去重\n(SHA-256 / 忽略 .gdoc 存根)"]
        Win32["dispatch_to_antigravity\n(Unicode 剪贴板 + 置顶 + UIA/SendInput)"]
        Mailer["SnapshotMailerThread\n(监控 code_snapshot.txt)"]
        HTTP --> Task --> Win32
    end

    IDE["目标桌面端\n(Antigravity IDE)"]
    SMTP["SMTP 邮箱回执\n(含白名单附件)"]

    Client -- "HTTP + X-Poke-Token\n(Tailscale / LAN)" --> HTTP
    Win32 -- "聚焦窗口 + 粘贴提交" --> IDE
    IDE -. "写入 code_snapshot.txt" .-> Mailer
    Mailer -- "SSL 465" --> SMTP
```

---

## 权限说明

以下权限全部提取自 [`app/src/main/AndroidManifest.xml`](app/src/main/AndroidManifest.xml)，仅用于核心通信与交互功能，不采集或上传任何用户隐私数据：

| 权限 / 组件声明 | 用途说明 | 隐私边界 |
| :--- | :--- | :--- |
| `android.permission.INTERNET` | 与用户自建的 Windows PC 监听网关进行 HTTP 通信（健康探测、任务预览、派单与快照拉取）。 | 仅连接用户在本地手动配置的节点 IP/端口，无任何第三方统计或云端上报。 |
| `android.permission.VIBRATE` | 驱动 `HapticEngine` 为棘轮旋钮、蓄力长按、唤醒成功/拦截提供触觉反馈。 | 仅触发本地震动马达，不涉及任何数据访问。 |
| `android.permission.BIND_QUICK_SETTINGS_TILE` | 声明于 `PokeTileService`，允许系统将「戳一戳」绑定至通知栏快捷设置磁贴。 | 仅响应用户主动点击磁贴事件。 |
| `usesCleartextTraffic="true"` | 允许在 Tailscale 加密组网或内网环境下直接访问 `http://<IP>:9527`。 | 建议仅在 Tailscale 私网或受信任局域网中使用，并务必修改默认 `X-Poke-Token`。 |

---

## 快速构建与运行

### 环境要求
- **Android 端**：JDK 17、Android SDK 35（`minSdk = 26`，`targetSdk = 35`）、Kotlin 2.0.21、AGP 8.13.2
- **PC 监听端**：Windows 10/11、Python 3.9+（纯标准库，无需安装第三方包）

### 1. 构建 Android APK
```powershell
.\gradlew.bat assembleDebug
# 输出路径：app\build\outputs\apk\debug\app-debug.apk
```

### 2. 配置并启动 Windows 监听网关
```powershell
# 1. 复制配置模板并填入自己的 Token / SMTP 信息（mailer_config.json 已被 .gitignore 忽略）
Copy-Item pc_listener\mailer_config.example.json pc_listener\mailer_config.json

# 2. 按需放行防火墙 TCP 9527（管理员权限）
pc_listener\setup_firewall.bat

# 3. 启动监听网关（或运行 install_autostart.bat 注册开机自启）
python -u pc_listener\poke_listener.py
```

<details>
<summary><b>展开查看目录结构与 PC 网关接口参考</b></summary>

### 工程目录树
```text
PokeBridge/
├── app/
│   ├── build.gradle.kts
│   └── src/main/
│       ├── AndroidManifest.xml
│       ├── java/com/qyj/pokebridge/
│       │   ├── MainActivity.kt               # 主界面交互、横竖屏布局与校准抽屉
│       │   ├── data/
│       │   │   ├── ConfigStore.kt            # SharedPreferences 本地持久化
│       │   │   └── PokeModels.kt             # 节点预设、派单模式与响应数据模型
│       │   ├── net/
│       │   │   └── PokeClient.kt             # OkHttp 异步请求与错误诊断
│       │   ├── tile/
│       │   │   └── PokeTileService.kt        # 通知栏快捷磁贴服务
│       │   └── ui/
│       │       ├── ChronoTriggerView.kt      # 自定义同轴棘轮触发器视图
│       │       └── HapticEngine.kt           # VibrationEffect 线性马达触觉引擎
│       └── res/                              # 竖屏/横屏布局、矢量图标、快捷键与主题
├── pc_listener/
│   ├── poke_listener.py                      # Windows HTTP 网关、Win32 唤醒与快照邮件线程
│   ├── mailer_config.example.json            # 网关与 SMTP 配置模板
│   ├── start_listener.bat                    # 一键启动脚本（自动打印 Tailscale IP）
│   ├── setup_firewall.bat                    # 放行入站 TCP 9527 防火墙规则
│   ├── install_autostart.bat                 # 创建最小化开机自启快捷方式
│   └── requirements.txt                      # 零第三方依赖说明
├── docs/images/                              # README 截图存放目录
├── build.gradle.kts
├── settings.gradle.kts
└── LICENSE
```

### PC 网关 HTTP API（默认监听 `:9527`，Header 需带 `X-Poke-Token`）
| 方法与路径 | 说明 |
| :--- | :--- |
| `GET /health` | 返回节点主机名、RTT、桥接目录状态、目标窗口在线状态与项目列表 |
| `GET /preview?project=<name>` | 预览指定项目最新有效 `.md` 任务标题、SHA-256、体积与是否已完工 |
| `GET /snapshot?project=<name>` | 读取 `from_antigravity/code_snapshot.txt` 摘要与更新时间 |
| `POST /poke` | 触发远程唤醒（支持 `workspace` / `lightweight` / `quick`、`force`、`mail_enabled`、`send_file`） |
| `POST /mail_state` | 同步指定项目的邮件布防与附件回传开关 |
| `POST /test_mail` | 发送一封 SMTP 测试邮件验证发信配置 |

</details>

---

## License

本项目基于 [MIT License](LICENSE) 开源。
