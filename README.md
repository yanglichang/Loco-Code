# LLM Idea Completion

基于 llama.cpp 本地推理或 DeepSeek API 的 JetBrains IDE 内联代码补全插件。
在编辑器光标处给出灰色 ghost text，支持多后端、流式输出、跨文件上下文、AST 代码图、RAG 增量索引。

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
        │   CrossFileContextGatherer  ── 轻量 IMPORTS 模式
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

### 上下文管线

```
项目源文件
    │
    ├── ProjectFileAnalyzer ── 单次 AST 解析
    │       ├── RAG chunks + embeddings
    │       └── Code Graph symbols + edges
    │
    ├── EmbeddingStore (SQLite) ── RAG 与 Graph 持久化项目缓存
    │       └── InMemoryVectorIndex + CodeGraphService 启动预热
    │
    ├── 保存后增量更新 / 删除移动全量校准 / 未保存文件内存覆盖
    │
    ├── 补全查询 ── 当前方法/类 → Graph BFS 最多 5 层
    │       └── 与 RAG 相似结果统一排序、去重、按预算注入
    │
    ├── CrossFileContextGatherer ── IMPORTS 模式
    │
    ├── ContextTruncator ── 按 budget 截断, 保持行边界
    │
    └── ApiContextBuilder ── 合并所有上下文 → 最终 prompt
```

## 后端支持

| 后端 | 模式 | 请求端点 | 探活端点 |
|------|------|---------|---------|
| **LLAMA_CPP** (本地) | Qwen FIM prompt (`<|fim_prefix|>…<|fim_suffix|>…<|fim_middle|>`) | `POST /completion` | `GET /health` |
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
- IntelliJ Platform 2023.3+ (sinceBuild=233, untilBuild=261.*)
- 本地 llama.cpp server 或 DeepSeek API Key

## 构建

```bash
.\gradlew.bat build         # 编译 + 测试
.\gradlew.bat runIde        # 启动沙盒 IDE 实例
.\gradlew.bat buildPlugin   # 打包 ZIP 到 build/distributions/
```

## 启动配置

### 系统要求

插件需要 `llama-server` 可执行文件（[llama.cpp](https://github.com/ggml-org/llama.cpp) 构建产物）用于代码补全和 RAG embedding。插件会自动按以下顺序查找：

1. 启动脚本同目录
2. 启动脚本的 `cd` 工作目录（解析 `.bat`/`.cmd`）
3. 系统 PATH

### 两种启动路径

**路径一：仅代码补全（推荐入门）**

手动启动一个 llama-server 加载补全模型：

```bash
llama-server --model qwen2.5-coder-7b.Q4_K_M.gguf --port 8080 --ctx-size 32768
```

**路径二：补全 + RAG 增量索引**

补全 server 与 embedding server 独立运行在不同端口：

```bash
# 终端 1：补全 server（端口 8080）
llama-server --model qwen2.5-coder-7b.Q4_K_M.gguf --port 8080 --ctx-size 32768

# 终端 2：embedding server（端口 8089，自动启动时无需手动执行）
llama-server --model bge-small-en-v1.5-q8_0.gguf --embedding --port 8089
```

### 启停脚本（可选）

配置启停脚本后，可从状态栏一键启停大模型：

```batch
@echo off
start "llama-server" /B llama-server --model C:\models\qwen.gguf --port 8080 --ctx-size 32768
```

### Embedding server 自动启动

启用 RAG 后，插件自动提取内置 35MB 的 `bge-small` 模型并启动 embedding server（默认 8089 端口），无需手动配置。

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
| Completion strategy | `SMART` | 自动判断单行/多行，也可开发者强制覆盖 |
| Max new lines | `64` | 补全结果最大行数 |
| 文件元信息 | ✅ | 在 prompt 中加入文件名/语言 ID |
| Prompt 缓存 | ❌ | llama.cpp cache_prompt |
| 流式补全 | ❌ | SSE 逐 token 推送 |

### 跨文件上下文

| 字段 | 默认值 | 说明 |
|------|--------|------|
| Cross-file context | `NONE` | NONE / IMPORTS；旧 SYMBOLS 自动迁移到 Code Graph |
| Cross-file max chars | `2000` | 跨文件片段总字符上限 |

### AST 代码图

| 字段 | 默认值 | 说明 |
|------|--------|------|
| 启用代码图 | ❌ | 开启后从持久化项目缓存查询调用图 |
| 图上下文字符上限 | `1000` | 相关代码注入 prompt 的字符上限 |

### RAG

| 字段 | 默认值 | 说明 |
|------|--------|------|
| 启用 RAG | ❌ | 开启后向量化索引项目代码 |
| 持续增量索引 | ❌ | 项目打开时从 SQLite 预热到内存，自动索引变化文件 |
| Embedding 服务端口 | `8089` | 内嵌 bge-small 模型推理端口 |
| 检索结果数 (topK) | `5` | 每次检索返回的代码块数 |
| RAG 上下文字符上限 | `2000` | RAG 结果注入 prompt 的字符上限 |

## 项目结构

```
src/main/kotlin/com/llmidea/completion/
├── action/
│   └── TriggerCompletionAction.kt      # Alt+\ 手动触发
├── ast/
│   ├── AstNode.kt                      # AST 节点数据模型 (Class/Method/Field/Call/Import)
│   ├── AstExtractor.kt                 # 纯函数 AST 提取 (正则/占位逻辑)
│   ├── TreeSitterParser.kt             # 主解析入口 (JNI 原生 → 正则降级)
│   ├── TreeSitterBridge.kt             # JNI 桥接 (native tree_sitter_jni)
│   └── TreeSitterLoader.kt             # 原生库加载器 (.dll/.so/.dylib)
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
├── conn/
│   ├── LlamaConnectionService.kt        # 应用级服务 (状态机 / 熔断 / 路由)
│   ├── ConnectionModels.kt              # 状态枚举 / 退避计算
│   ├── ConnectionStateTransition.kt     # 状态转移纯函数
│   ├── ConnectionStatusBarWidget.kt     # 状态栏 widget
│   ├── ConnectionStatusText.kt          # 状态文本格式化
│   └── ApiContextBuilder.kt             # 上下文拼接工具
├── graph/
│   ├── CodeGraph.kt                     # 代码图数据模型 (符号 + 边)
│   ├── GraphBuilder.kt                  # AST → 代码图构建器
│   └── CodeGraphService.kt              # 应用级服务 (缓存 / 查询)
└── rag/
    ├── EmbeddingClient.kt               # llama.cpp /embedding HTTP 客户端
    ├── EmbeddingServerRunner.kt          # 内嵌 embedding 进程管理
    ├── EmbeddingStore.kt                # SQLite 向量存储 (持久化 + 预热)
    ├── InMemoryVectorIndex.kt           # 内存向量索引 (AtomicReference 按文件分片)
    ├── CodeIndexer.kt                   # 增量代码索引器 (文件级 all-or-nothing)
    ├── RagIndexProfile.kt               # 索引 profile (模型 + 维度 + chunker 版本)
    ├── EmbeddingScheduler.kt            # 优先级调度 (补全 > 查询 > 索引)
    ├── RagProjectIndexService.kt        # 项目级生命周期 (预热 / VFS 监听 / reconcile)
    ├── RagRetriever.kt                  # RAG 检索入口 (预取/缓存)
    ├── RagFormatter.kt                  # 检索结果格式化
    └── RagAutoIndexActivity.kt          # 启动时触发项目索引服务
```

## 关键特性

### 可取消 HTTP 请求

`HttpClient.sendAsync()` + `suspendCancellableCoroutine`，协程取消时同步 `Future.cancel()`，旧推理不占用 server 槽位。响应返回后校验文档 modification stamp，旧版本响应不展示。

### 多层上下文管线

从文件 PSI 树出发，经 RAG 向量检索、AST 代码图、跨文件引用收集、行边界截断，最终由 `ApiContextBuilder` 合并为完整 prompt。各层独立开关，按预算分配字符。

### AST 代码图

`TreeSitterParser` 通过 JNI 调用原生 tree-sitter 解析 30+ 语言，`GraphBuilder` 构建符号表与调用/继承边，`CodeGraphService` 维护项目级缓存，补全时从光标所在符号出发 BFS 遍历相关符号注入 prompt。

### RAG 增量索引

内置 `bge-small-en-v1.5-q8_0.gguf` 嵌入模型（35MB），`EmbeddingServerRunner` 自动管理 embedding 推理进程。

启动流程：项目打开 → SQLite schema 迁移 → 校验 embedding profile 和向量维度 → 加载向量到 `InMemoryVectorIndex` → 状态 READY。数据库预热不需要 embedding server。

增量判断：大小 + 修改时间相同 → 完全跳过；内容 Hash 相同 → 只更新元数据；内容变化 → 按 chunk Hash 复用旧向量。

补全热路径不访问 SQLite，只读 `RagRetriever` 的格式化缓存，后台 prefetch 查询 embedding 延迟 500ms，让代码补全优先进入模型。

`EmbeddingScheduler` 定义优先级：本地代码补全 > RAG 查询 embedding > 批量索引 embedding。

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
- ✅ Tree-sitter JNI 原生解析 + 正则降级双路径
- ✅ SQLite 向量存储 + 余弦相似度检索 + 内存预热
- ✅ 增量索引：未修改文件跳过、chunk Hash 复用、文件级 all-or-nothing
- ✅ 补全热路径 0 SQLite 调用
- ✅ embedding 查询/索引优先级调度
- ✅ 核心 FIM、清洗、HTTP、配置、状态、AST、RAG 组件均有自动测试
