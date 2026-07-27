# LLM Idea Completion

基于 llama.cpp 本地推理或 DeepSeek API 的 JetBrains IDE 内联代码补全插件。
在编辑器光标处给出灰色 ghost text，支持智能单行/多行补全、流式输出，以及
由 RAG 与 Code Graph 共同驱动的持久化项目上下文。

当前版本：`0.4.3`

## 主要能力

- 自动判断本次应该补单行还是多行，也可在开发者设置中强制覆盖。
- 本地 llama.cpp 与 DeepSeek API 共用同一套补全、清洗和项目上下文流程。
- 一个「构建项目缓存」按钮同时构建 RAG 代码块与 Code Graph。
- Graph 持久化到 SQLite，项目打开时只做一次内存预热。
- 文件保存后增量更新；删除、移动、重命名和 Git 批量切换自动校准。
- 补全时从当前方法或类出发查询调用图，双向递归最多 5 层。
- Graph 与 RAG 结果合并打分、去重后再按上下文预算发送给模型。
- 本地模型默认复用相似 Prompt 的 KV Cache，连续补全显著降低首字延迟。
- 补全热路径不访问 SQLite，也不执行跨文件 `PsiReference.resolve`。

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

默认模型名为 `deepseek-v4-flash`，可在高级设置中改成 API 端点实际支持的 FIM 模型。
README 不固定记录云端价格，具体可用模型和计费以服务提供方为准。

## 环境要求

- JDK 17+
- Gradle 8.10.2 (仓库自带 wrapper)
- IntelliJ Platform 2023.3+ (sinceBuild=233, untilBuild=261.*)
- 本地 llama.cpp server 或 DeepSeek API Key

## 安装

1. 执行 `.\gradlew.bat build` 和 `.\gradlew.bat buildPlugin`，或者使用已经生成的 ZIP。
2. 在 JetBrains IDE 中打开 Settings → Plugins。
3. 点击齿轮菜单 → Install Plugin from Disk。
4. 选择 `build/distributions/idea-completion-plugin-0.4.3.zip` 并重启 IDE。

## 构建

```bash
.\gradlew.bat build         # 编译 + 测试
.\gradlew.bat runIde        # 启动沙盒 IDE 实例
.\gradlew.bat buildPlugin   # 打包 ZIP 到 build/distributions/
```

## 启动配置

### 系统要求

本地补全或 RAG embedding 需要 `llama-server` 可执行文件
（[llama.cpp](https://github.com/ggml-org/llama.cpp) 构建产物）。只使用 DeepSeek API
且关闭项目上下文时不需要本地 llama-server。插件会自动按以下顺序查找：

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
llama-server --model bge-small-en-v1.5-q8_0.gguf --embedding --n-gpu-layers 0 --port 8089
```

### 启停脚本（可选）

配置启停脚本后，可从状态栏一键启停大模型：

```batch
@echo off
start "llama-server" /B llama-server --model C:\models\qwen.gguf --port 8080 --ctx-size 32768
```

### Embedding server 自动启动

启用 RAG 后，插件自动提取内置 35MB 的 `bge-small` 模型并启动 embedding server（默认 8089 端口），无需手动配置。

## 快速开始

1. 打开 Settings → Tools → LLM Idea Completion。
2. 选择 **本地模型** 或 **DeepSeek API**，填写连接参数并点击「测试连接」。
3. 补全范围默认自动判断单行或多行，无需手动切换。
4. 需要项目级代码理解时，勾选「使用项目上下文（推荐）」。
5. 第一次使用当前项目时点击「构建项目缓存」；完成后无需重复手动构建。
6. 打开代码文件正常输入，或用 `Alt+\` 立即请求一次补全。

| 快捷键 | 功能 |
|--------|------|
| `Alt+\` | 手动请求新建议 (DirectCall，跳过防抖) |
| `Tab` | 接受当前 ghost text |
| `Esc` | 取消/隐藏当前 ghost text |

## 项目缓存

### 第一次构建

「构建项目缓存」会遍历项目内容根目录中的受支持源码。每个文件只解析一次 AST，
然后同时生成：

- RAG 代码块与 embedding；
- Code Graph 的类、方法、字段、调用和继承关系。

Graph 与 RAG 保存在同一个项目级 SQLite 数据库中。Embedding 服务暂时不可用时，
Graph 仍会独立提交，普通补全也会继续工作。

### 自动更新

| 变化 | 更新行为 |
|------|----------|
| 普通保存 | 750ms 合并防抖后，只重建发生变化的文件 |
| 未保存编辑 | 输入空闲后生成内存 Graph 覆盖层，不写 SQLite |
| 删除文件 | 同时删除该文件的 RAG 和 Graph 缓存 |
| 移动或重命名 | 执行项目校准，移除旧路径并写入新路径 |
| Git checkout/pull 等批量变化 | 合并事件后执行一次项目校准 |
| 项目重新打开 | 从 SQLite 预热到内存，不重新解析未变化源码 |

增量判断依次使用文件元数据、内容 Hash 和 chunk Hash。未变化文件完全跳过；
代码块未变化时复用原 embedding。

### 补全查询流程

```text
当前光标
  → 定位当前方法或类
  → 查询 Code Graph（双向 BFS，最多 5 层，循环去重）
  → 从内存符号倒排表取得相关代码块
  → 与 RAG 相似代码合并打分
  → 按文件与行范围去重
  → 按字符预算放入 Prompt
```

Graph 命中会获得额外相关度加权；同一个代码块同时被 Graph 和 RAG 命中时只发送一次。
这条热路径只读内存快照，不查询 SQLite。

### 缓存位置与重建时机

数据库位于 IntelliJ system 目录下的：

```text
llmidea-rag/{project.locationHash}/index.db
```

正常使用依靠自动增量更新。只有以下情况建议点击「重建项目缓存」：

- 第一次为项目启用项目上下文；
- 大规模切换分支后发现缓存统计明显异常；
- 修改 embedding 模型、端口或索引配置后需要重新生成向量；
- 日志持续显示项目缓存部分失败。

### 本地模型与云端模型的数据

两种后端使用相同的 prefix、suffix、imports、RAG 和 Graph 项目上下文。
区别仅在传输格式：

- llama.cpp：拼成 Qwen FIM Prompt 后发送到 `/completion`；
- DeepSeek API：prefix/suffix 分字段发送到 `/beta/completions`。

因此启用云端后端时，选中的项目代码上下文会发送到 API 服务。API Key 保存在
JetBrains PasswordSafe/系统 keystore 中，不写入插件 XML，也不会出现在日志里。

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

## 日志与延迟排查

通过 Help → Show Log in Explorer/Finder 打开 `idea.log`。日志不会记录代码正文、
补全响应正文或 API Key，可以按下面的标记过滤：

| 标记 | 用途 |
|------|------|
| `completion.trace` | 一次补全从触发、范围判断、上下文准备到完成的总链路 |
| `project_cache.build` | 全量项目缓存的开始、结束、文件数和总耗时 |
| `project_cache.file` | 单文件 Graph/RAG 更新结果、符号数、边数、chunk 数和耗时 |
| `graph.refresh` | 未保存文档的内存 Graph 刷新、过期丢弃和解析耗时 |

重点看 `completion.trace ... phase=context` 中的 `snapshotMs`、`crossFileMs`、
`ragLookupMs`、`graphLookupMs`、`prepMs`，`phase=prompt` 中的 `promptChars`
和 `cachePrompt`，以及 `phase=model_timing` 中的 `cacheHit`、`cacheTokens`、
`evaluatedTokens`、`promptEvalMs`。如果
`prepMs` 很低但 `totalMs` 很高，瓶颈通常在模型推理或网络；如果
`graphLookupMs` 持续偏高，则需要检查项目缓存规模和 Graph 命中数量。

## 配置

Settings → Tools → LLM Idea Completion:

普通用户只需要关注：后端、连接信息、补全范围、响应偏好、项目上下文开关、
「构建项目缓存」和「测试连接」。Temperature、字符预算、RAG/Graph 细分项、
Embedding 端口等实现参数默认隐藏在开发者设置中。

### 连接

| 字段 | 默认值 | 说明 |
|------|--------|------|
| 后端 | `本地模型` | 本地 llama.cpp / DeepSeek API |
| Server URL | `http://127.0.0.1:8080` | llama.cpp server 地址 |
| API Key | (空) | DeepSeek API Key (走系统 keystore) |
| API Base URL | `https://api.deepseek.com` | DeepSeek API 地址 |
| API 模型 | `deepseek-v4-flash` | DeepSeek 模型名 |

### 普通用户选项

| 字段 | 默认值 | 说明 |
|------|--------|------|
| 启用 LLM 补全 | ✅ | 补全总开关 |
| 打字时自动触发 | ✅ | 关闭后仍可用 `Alt+\` 手动触发 |
| 响应偏好 | `均衡` | 快速 / 均衡 / 更完整 |
| 使用项目上下文 | ❌ | 同时启用 RAG、Code Graph 和自动增量更新 |

### 开发者：生成参数

| 字段 | 默认值 | 范围 | 说明 |
|------|--------|------|------|
| Temperature | `0.2` | 0.0–2.0 | 采样温度 |
| n_predict | `128` | 1–4096 | 最大生成 token 数 |

### 开发者：触发行为

| 字段 | 默认值 | 说明 |
|------|--------|------|
| Debounce (ms) | `300` | 自动触发防抖 |

### 开发者：上下文预算（字符数）

| 字段 | 默认值 | 说明 |
|------|--------|------|
| Prefix chars | `6000` | 光标前保留末尾 |
| Suffix chars | `2000` | 光标后保留开头 |
| Context chars | `28000` | 模型上下文窗口 |
| Max file chars | `200000` | 超过此大小的文件跳过 |
| Disabled languages | (空) | 逗号分隔语言 ID |

### 开发者：补全与输出

| 字段 | 默认值 | 说明 |
|------|--------|------|
| Completion strategy | `SMART` | 自动判断单行/多行，也可开发者强制覆盖 |
| Max new lines | `64` | 补全结果最大行数 |
| 文件元信息 | ✅ | 在 prompt 中加入文件名/语言 ID |
| 加速连续补全 | ✅ | 仅本地 llama.cpp；复用相似 Prompt 的 KV Cache |
| 流式补全 | ❌ | SSE 逐 token 推送 |

### 开发者：跨文件上下文

| 字段 | 默认值 | 说明 |
|------|--------|------|
| Cross-file context | `NONE` | NONE / IMPORTS；旧 SYMBOLS 自动迁移到 Code Graph |
| Cross-file max chars | `2000` | 跨文件片段总字符上限 |

### 开发者：Code Graph

| 字段 | 默认值 | 说明 |
|------|--------|------|
| 启用代码图 | ❌ | 开启后从持久化项目缓存查询调用图 |
| 图上下文字符上限 | `1000` | 相关代码注入 prompt 的字符上限 |

### 开发者：RAG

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
│   ├── CompletionScopeClassifier.kt     # 智能单行/多行范围判断
│   ├── LlamaClient.kt                   # llama.cpp HTTP 客户端 (可取消)
│   ├── OpenAiFimClient.kt               # DeepSeek API 客户端
│   ├── FimPromptBuilder.kt              # Qwen FIM prompt 拼装
│   ├── ProjectContextFormatter.kt       # Graph + RAG 合并排序与去重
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
│   ├── SettingsUiProfile.kt             # 普通用户配置档位映射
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
│   └── CodeGraphService.kt              # 项目级持久化基座 + 内存覆盖层查询
└── rag/
    ├── EmbeddingClient.kt               # llama.cpp /embedding HTTP 客户端
    ├── EmbeddingServerRunner.kt          # 内嵌 embedding 进程管理
    ├── EmbeddingStore.kt                # RAG + Graph SQLite 项目缓存
    ├── InMemoryVectorIndex.kt           # 内存向量索引 + 符号倒排表
    ├── ProjectFileAnalyzer.kt           # 单次 AST → chunks + Graph
    ├── CodeIndexer.kt                   # 统一项目缓存增量构建器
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

从当前文件 prefix/suffix 出发，加入轻量 imports、RAG 和 Code Graph 项目代码，
再由 `ContextBudget`、`ContextTruncator` 与 `ApiContextBuilder` 生成最终 Prompt。
旧版同步 `SYMBOLS` 解析已经移除并迁移到持久化 Graph。

### AST 代码图

`TreeSitterParser` 通过 JNI 调用原生 tree-sitter 解析 30+ 语言，无法使用原生库时
降级到正则提取。`GraphBuilder` 构建符号表与调用/继承边，图谱写入 SQLite；
`CodeGraphService` 在内存中合并磁盘基座和未保存文件覆盖层。补全查询最多递归
5 层，并通过 visited 集合终止循环。

### RAG 增量索引

内置 `bge-small-en-v1.5-q8_0.gguf` 嵌入模型（35MB），`EmbeddingServerRunner` 自动管理 embedding 推理进程。

启动流程：项目打开 → SQLite schema 迁移 → 校验 embedding profile 和向量维度
→ 同时加载向量与 Graph → 状态 READY。数据库预热不需要 embedding server。

增量判断：大小 + 修改时间相同 → 完全跳过；内容 Hash 相同 → 只更新元数据；内容变化 → 按 chunk Hash 复用旧向量。

补全热路径不访问 SQLite，只读 `RagRetriever` 的预计算相似结果、
`InMemoryVectorIndex` 的符号倒排表和 `CodeGraphService` 的 Graph 快照。
后台 prefetch 查询 embedding 延迟 500ms，让代码补全优先进入模型。

`EmbeddingScheduler` 定义优先级：本地代码补全 > RAG 查询 embedding > 批量索引 embedding。

### 结果清洗

`CompletionSanitizer` 去除 `<|fim_prefix|>` 等特殊 token、Markdown 围栏、NUL 控制字符，计算 suffix 最长安全重叠并去重，保留前导缩进。

### 配置校验

`CompletionSettingsValidator` 纯函数校验，`apply()` 时全字段通过再原子写回，非法输入抛 `ConfigurationException`。`loadState()` 后自动规范化损坏值。

### 熔断与退避

连续失败 3 次后熔断，指数退避 (2s → 4s → 8s → 60s)。手动触发、配置变更、测试连接时立即解除熔断。

## 验证记录

0.4.3 补丁验证：

- ✅ 本地 llama.cpp 默认开启 `cache_prompt`，DeepSeek 后端不使用该参数
- ✅ 相同分数的项目上下文使用稳定文件顺序，提高连续请求缓存命中率
- ✅ 调用日志记录 Prompt 字符数、缓存命中 token、实际计算 token 和模型计时
- ✅ 设置界面使用「加速连续补全（推荐）」隐藏 KV Cache 实现细节
- ✅ `.\gradlew.bat clean build`：320 项测试通过，0 失败
- ✅ `.\gradlew.bat buildPlugin`：生成 0.4.3 可安装 ZIP

0.4.2 补丁验证：

- ✅ 严格探测 `/embedding` 协议，健康服务直接复用，不再重复启动
- ✅ 精确迁移清理插件旧版重复/GPU embedding 进程，不触碰补全模型
- ✅ 内置 BGE server 固定 CPU-only，GPU 专供主补全模型
- ✅ 启动必须通过就绪探测，失败进程立即回收
- ✅ 插件退出只停止自己启动的服务，复用的外部服务仅解除跟踪
- ✅ `.\gradlew.bat test`：317 项测试通过，0 失败

0.4.1 补丁验证：

- ✅ Code Graph 预构建邻接索引，补全时只遍历命中的局部子图
- ✅ 10,000 节点图的索引预热与 5 层查询约 22ms
- ✅ 超长方法和压缩单行源码按 embedding 安全长度切块
- ✅ embedding chunker profile 升级，安装后自动重建旧 RAG 向量
- ✅ `.\gradlew.bat test`：313 项测试通过，0 失败

0.4.0 发布前验证：

- ✅ `.\gradlew.bat test`：311 项测试通过，0 失败
- ✅ `.\gradlew.bat build`：编译、插桩、测试与 searchable options 构建通过
- ✅ `.\gradlew.bat buildPlugin`：生成可安装 ZIP
- ✅ IC 2023.3.8 沙盒成功加载插件 `0.4.0`
- ✅ Tree-sitter 原生路径正确保留所属类并生成调用边
- ✅ Graph SQLite 持久化、重启预热和 embedding profile 变更隔离
- ✅ 文件删除同时清理 RAG 与 Graph
- ✅ Graph 5 层边界、反向查询、循环终止和结果去重
- ✅ Graph 与 RAG 合并排序、重叠代码块去重和严格字符预算
- ✅ 旧 `SYMBOLS` 配置迁移到 `IMPORTS + Code Graph`
- ✅ 补全热路径 0 SQLite 调用，符号回取使用内存倒排表
