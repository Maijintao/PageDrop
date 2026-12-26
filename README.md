# 抄录（ChaoLu）

极简黑白风格的 Android 全局划词抄录应用。平时完全静默隐藏，在任意 App 中选中文字时自动浮现系统级黑白浮窗，支持一键另起一行追加到本机备忘录/其他 App 上次打开的页面、Notion 页面、本地 Markdown 文档或远端 MCP 服务。

---

## 核心功能

1. **静默系统级划词浮窗（无常驻悬浮球）**
   - 平时 100% 隐身，不遮挡阅读界面。
   - 三层全应用兼容检测（`SelectionAccessibilityService`）：
     - **标准选区层**：监听 `TYPE_VIEW_TEXT_SELECTION_CHANGED` 直接获取选中文本。
     - **通用浮窗识别层**：自动识别 X（Twitter）、Chrome、Compose/WebView 等自绘选词浮窗（含 `复制` + `全选` 等按钮），同步浮现抄录栏；点击「抄录」时自动触发原应用复制并静默写入。
     - **复制兜底层**：在自定义画布阅读器（如部分 PDF/电子书）点击「复制」后，静默弹出数秒抄录胶囊。
   - 同时保留 Android 原生 `ACTION_PROCESS_TEXT` 与 `ACTION_SEND` 菜单兜底。

2. **浮窗全自定义**
   - **位置**：跟随选区 / 固定顶部 / 固定底部 / 固定右侧 + 垂直微调（`-120 dp ~ +120 dp`）
   - **大小**：紧凑 / 标准 / 大号
   - **形状与配色**：胶囊 / 圆角 / 直角 + 白底黑字 / 黑底白字
   - **停留秒数**：`2 ~ 20 秒` 自由调节，或设为「常驻（手动关闭）」
   - 支持在设置面板内一键实时预览。

3. **5 种追加目标**
   - **本机备忘录 / 其他 App**：直接唤起目标 App 后台原任务回到**上一次打开的页面**（不跳新建页），定位正文编辑区（避开标题栏），自动换行（`\n`）追加粘贴，完成后可自动返回原阅读页；支持可选「对话 App 自动点发送」。
   - **内置抄录本**：离线静默追加至应用首页时间线，支持单条复制、分享、删除、一键复制全部。
   - **本地文档（`.md` / `.txt`）**：通过系统 SAF 绑定或新建文档（支持 Obsidian 等本地库），静默追加至文件末尾。
   - **Notion 页面**：官方 REST API（`PATCH /v1/blocks/{page_id}/children`）直连静默追加段落/引用/列表块。
   - **MCP 远端服务**：内置 Streamable HTTP JSON-RPC 2.0 客户端，支持自定义 Endpoint、Bearer Token、Tool 名称与附加参数 JSON。

4. **极简黑白设计 & Notability 风格图标**
   - 全应用严格纯黑白灰，零彩色强调。
   - 自适应矢量图标参考 Notability 的斜向钢笔/铅笔语言做纯黑白设计。

---

## 项目结构

```text
app/src/main/java/com/chaolu/clipper/
├── MainActivity.kt                  # 主界面、黑白极简抄录本、底部抽屉设置面板
├── SelectionAccessibilityService.kt # 静默划词浮窗、三层全应用识别、原页面自动换行追加引擎
├── ClipboardCaptureActivity.kt      # 1 帧透明焦点页，兼容 Android 10–16 安全读取剪贴板
├── ProcessTextActivity.kt           # 系统划词菜单（ACTION_PROCESS_TEXT）与分享兜底
└── data/
    ├── PrefsStore.kt                # 本地配置、浮窗外观参数与内置抄录本存储
    └── ClipDispatcher.kt            # 统一追加分发器（备忘录/本地文件/Notion/MCP/本机App）
```

---

## 本地编译与无线调试（ADB）

### 环境要求
- JDK 17+
- Android SDK（`compileSdk = 35`，`minSdk = 26`）
- Gradle 8.8+

### 构建与无线安装
1. 在项目根目录创建 `local.properties` 指定本机 Android SDK 路径：
   ```properties
   sdk.dir=/你的/Android/Sdk/路径
   ```
2. 编译 Debug APK：
   ```bash
   gradle assembleDebug
   ```
3. 通过无线调试直接安装到平板/手机：
   ```bash
   adb connect <设备局域网IP>:<无线调试端口>
   adb install -r app/build/outputs/apk/debug/app-debug.apk
   ```
4. 实时查看日志（便于针对具体 App 调试无障碍节点与自动粘贴）：
   ```bash
   adb logcat | grep -i chaolu
   ```
