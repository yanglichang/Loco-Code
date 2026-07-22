# LLM Idea Completion

基于 llama.cpp 本地推理或 DeepSeek API 的 JetBrains IDE 内联代码补全插件。
在编辑器光标处给出灰色 ghost text，支持多种后端、流式输出、跨文件上下文和连接状态反馈。

## 架构

```
JetBrains IDE (ghost text)
        │  InlineCompletionProvider (DebouncedInlineCompletionProvider)
        ▼
LlamaCompletionProvider  ── 防抖 + 取消 + 文档版本校验
        │
        ▼
LlamaConnectionService  ── 状态机 / 熔断 / 按 backend 路由
        │
        ├── LLAMA_CPP:
        │   FimPromptBuilder  ── Qwen FIM prompt 拼装
        │   ContextTruncator  ── 行边界 + code point 完整截断
        │   ContextBudget     ── prefix/suffix/crossFile/nPredict 预算分配
        │   CrossFileContextGatherer  ── IMPORTS / SYMBOLS 模式
        │   LlamaClient       ── POST /completion (可取消, 可选 SSE 流式)
        │
        └── DEEPSEEK_API:
            OpenAiFimClient   ── POST /beta/completions (Authorization: Bearer)
        │
        ▼
CompletionSanitizer  ── 去特殊 token / 控制字符 / 围栏 / suffix 去重 / 行数上限
        │
        ▼
InlineCompletionSuggestion.withFlow  ── ghost text 渐进或一次性展示
```

## 后端支持

| 后端 | 模式 | 请求端点 | 探活端点 |
|------|------|---------|---------|
| **LLAMA_CPP** (本地) | Qwen FIM prompt (`<\|fim_prefix\|>…<\|fim_suffix\|>…<\|fim_middle\|>`) | `POST /completion` | `GET /health` |
| **DEEPSEEK_API** (云端) | prefix/suffix 直发 | `POST /beta/completions` | `GET /models` |

## 模型选型

### 本地 (llama.cpp)

| 模型 | 用途 | 备注 |
|------|------|------|
| **Qwen2.5-Coder-7B Base** (Q4_K_M, ~4.4GB) | 默认 | 原生 FIM 训练，inline 补全主场，输出干净 |
| Qwen2.5-Coder-7B-Instruct | 备选 | FIM token 可用但 SFT 倾向多写注释 |

### 云端 (DeepSeek API)

| 模型 | 价格 (输入/输出, 每百万 token) | 特点 |
|------|-------------------------------|------|
| `deepseek-v4-flash` | $0.14 / $0.28 | 便宜，补全够用 |
| `deepseek-v4-pro` | $0.435 / $0.87 | 3 倍价，推理更强 |

## 环境要求

- JDK 17+
- Gradle 8.10.2 (仓库自带 wrapper)
- IntelliJ Platform 2023.3+ (sinceBuild=233)
- 本地 llama.cpp server 或 DeepSeek API Key

## 构建

```bash
.\gradlew.bat build         # 编译 + 测试
.\gradlew.bat runIde        # 启动沙盒 IDE 实例
.\gradlew.bat buildPlugin   # 打包 ZIP 到 build/distributions/
```

## 使用

1. 配置后端：Settings → Tools → LLM Idea Completion
2. 选择 **LLAMA_CPP**（本地）或 **DEEPSEEK_API**（云端）
3. 填写对应连接参数，点击「测试连接」
4. 打开代码文件，正常打字自动触发补全

| 快捷键 | 功能 |
|--------|------|
| `Alt+\` | 手动请求新建议 (DirectCall，跳过防抖) |
| `Tab` | 接受当前 ghost text |
| `Esc` | 取消/隐藏当前 ghost text |

## 连接状态

IDE 右下角状态栏显示连接状态：

| 图标 | 状态 | 含义 |
|------|------|------|
| `Llama …` | UNKNOWN | 初始 / 未探活 |
| `Llama ⟳` | CONNECTING | 正在探活 |
| `Llama ✓` | READY | 服务器可用 |
| `Llama ✗` | OFFLINE | 连不上 / 超时 |
| `Llama ⚠` | ERROR | 协议错误 / HTTP 5xx |

连续失败 3 次后熔断，指数退避 (2s → 60s)。点击状态栏可解除熔断或打开设置。

## 配置

Settings → Tools → LLM Idea Completion:

### 连接

| 字段 | 默认值 | 说明 |
|------|--------|------|
| 后端 | `LLAMA_CPP` | LLAMA_CPP / DEEPSEEK_API |
| Server URL | `http://127.0.0.1:8080` | llama.cpp server 地址 |
| API Key | (空) | DeepSeek API Key (走系统 keystore) |
| API Base URL | `https://api.deepseek.com` | DeepSeek API 地址 |
| API 模型 | `deepseek-v4-flash` | DeepSeek 模型名 |
| Model alias | `qwen-7b-coder` | 仅显示用 |
| Model variant | `base` | base / instruct |

### 生成参数

| 字段 | 默认值 | 范围 | 说明 |
|------|--------|------|------|
| Temperature | `0.2` | 0.0–2.0 | 采样温度 |
| n_predict | `128` | 1–4096 | 最大生成 token 数 |

### 触发行为

| 字段 | 默认值 | 说明 |
|------|--------|------|
| 启用 LLM 补全 | ✅ | 总开关 |
| 打字时自动触发 | ✅ | 关闭后只能用 Alt+\ |
| Debounce (ms) | `300` | 自动触发防抖 |

### 上下文预算 (字符数)

| 字段 | 默认值 | 说明 |
|------|--------|------|
| Prefix chars | `6000` | 光标前保留末尾 |
| Suffix chars | `2000` | 光标后保留开头 |
| Context chars | `28000` | 模型上下文窗口 |
| Max file chars | `200000` | 超过此大小的文件跳过 |
| Disabled languages | (空) | 逗号分隔语言 ID |

### 补全模式

| 字段 | 默认值 | 说明 |
|------|--------|------|
| Completion mode | `MULTI_LINE` | SINGLE_LINE / MULTI_LINE |
| Max new lines | `64` | 补全结果最大行数 |
| 文件元信息 | ✅ | 在 prompt 中加入文件名/语言 ID |
| Prompt 缓存 | ❌ | llama.cpp cache_prompt |
| 流式补全 | ❌ | SSE 逐 token 推送 |

### 跨文件上下文

| 字段 | 默认值 | 说明 |
|------|--------|------|
| Cross-file context | `NONE` | NONE / IMPORTS / SYMBOLS |
| Cross-file max chars | `2000` | 跨文件片段总字符上限 |

## 项目结构

```
src/main/kotlin/com/llmidea/completion/
├── action/
│   └── TriggerCompletionAction.kt      # Alt+\ 手动触发
├── completion/
│   ├── LlamaCompletionProvider.kt       # DebouncedInlineCompletionProvider
│   ├── LlamaClient.kt                   # llama.cpp HTTP 客户端 (可取消)
│   ├── OpenAiFimClient.kt               # DeepSeek API 客户端
│   ├── FimPromptBuilder.kt              # Qwen FIM prompt 拼装
│   ├── CompletionSanitizer.kt           # 结果清洗 (特殊 token / 围栏 / 去重)
│   ├── ContextBudget.kt                 # 上下文预算分配
│   ├── ContextTruncator.kt              # 行边界 + code point 截断
│   ├── CrossFileContextGatherer.kt      # 跨文件上下文收集
│   ├── LanguageGate.kt                  # 按语言 ID 过滤
│   └── FailureNotifier.kt               # 手动失败气球通知
├── config/
│   ├── CompletionSettings.kt            # @State 持久化配置
│   ├── CompletionConfigurable.kt        # 设置页 UI
│   ├── CompletionSettingsValidator.kt   # 配置校验
│   └── ApiKeyStore.kt                   # API Key 安全存储 (PasswordSafe)
└── conn/
    ├── LlamaConnectionService.kt        # 应用级服务 (状态机 / 熔断 / 路由)
    ├── ConnectionModels.kt              # 状态枚举 / 退避计算
    ├── ConnectionStateTransition.kt     # 状态转移纯函数
    ├── ConnectionStatusBarWidget.kt     # 状态栏 widget
    └── ConnectionStatusText.kt          # 状态文本格式化
```

## 关键特性

### 可取消 HTTP 请求

`HttpClient.sendAsync()` + `suspendCancellableCoroutine`，协程取消时同步 `Future.cancel()`，旧推理不占用 server 槽位。响应返回后校验文档 modification stamp，旧版本响应不展示。

### 结果清洗

`CompletionSanitizer` 去除 `<|fim_prefix|>` 等特殊 token、Markdown 围栏、NUL 控制字符，计算 suffix 最长安全重叠并去重，保留前导缩进。

### 配置校验

`CompletionSettingsValidator` 纯函数校验，`apply()` 时全字段通过再原子写回，非法输入抛 `ConfigurationException`。`loadState()` 后自动规范化损坏值。

### 熔断与退避

连续失败 3 次后熔断，指数退避 (2s → 4s → 8s → 60s)。手动触发、配置变更、测试连接时立即解除熔断。

## 验证记录

- ✅ `.\gradlew.bat compileKotlin` 通过
- ✅ `.\gradlew.bat runIde` 沙盒 IDE 启动，插件加载无报错
- ✅ 手动触发 `Alt+\` 正确走 DirectCall 路径
- ✅ HTTP 请求可取消，旧响应不污染新文档
- ✅ 非法配置无法应用，损坏 XML 自动规范化
- ✅ 特殊 token / 围栏 / 控制字符 / suffix 重复全部清洗
- ✅ 状态栏显示连接状态，熔断后自动触发不发请求
- ✅ 核心 FIM、清洗、HTTP、配置、状态组件均有自动测试