# LLM Idea Completion 使用手册

基于本地 llama.cpp 推理或 DeepSeek API 的 JetBrains IDE 内联代码补全插件。
在编辑器光标处给出灰色 ghost text，支持多后端、流式输出、跨文件上下文、AST 代码图、RAG 增量索引。

## 目录

- [快速开始](#快速开始)
- [安装插件](#安装插件)
- [后端配置](#后端配置)
  - [本地 llama.cpp](#本地-llamacpp)
  - [DeepSeek API](#deepseek-api)
- [使用补全](#使用补全)
- [设置项参考](#设置项参考)
- [RAG 增量索引](#rag-增量索引)
- [AST 代码图](#ast-代码图)
- [跨文件上下文](#跨文件上下文)
- [连接状态与排错](#连接状态与排错)
- [常见问题](#常见问题)

---

## 快速开始

三步上手：

1. 安装插件 ZIP（见下文）
2. 配置后端：本地 llama.cpp server 或 DeepSeek API Key
3. 在 IDE 中打开任意代码文件开始打字，灰色 ghost text 即补全建议，`Tab` 接受

---

## 安装插件

### 从磁盘安装 ZIP

1. 获取 `idea-completion-plugin-0.3.0.zip`（位于 `build/distributions/`）
2. IDE → `File` → `Settings`（Windows）/ `Preferences`（macOS）
3. 左侧选 `Plugins` → 顶部齿轮图标 → `Install Plugin from Disk...`
4. 选择 ZIP 文件 → 重启 IDE

### 从源码构建

```powershell
git clone <repo>
cd idea-completion-plugin
.\gradlew.bat build       # 编译 + 测试
.\gradlew.bat buildPlugin # 打包到 build/distributions/
```

要求：JDK 17，Gradle 8.10.2（仓库自带 wrapper）。

---

## 启动配置

### 系统要求

插件本身不依赖任何外部服务即可加载，但以下功能需要对应的可执行文件：

| 组件 | 可执行文件 | 来源 | 用途 |
|------|-----------|------|------|
| 代码补全 | `llama-server`（或 `llama-server.exe`） | [llama.cpp](https://github.com/ggml-org/llama.cpp) 构建产物 | 提供 `/completion` 端点，加载 Qwen2.5-Coder 等补全模型 |
| RAG 索引 | 同上 `llama-server` | 同上 | 提供 `/embedding` 端点，加载 bge-small 等嵌入模型 |
| 启停脚本 | 任意 `.bat` / `.cmd` / `.ps1` / `.sh` | 用户自行编写 | 一键启动/停止大模型进程 |

### 两种启动路径

#### 路径一：仅代码补全（推荐入门）

只需一个运行中的 llama.cpp server 加载补全模型：

```bash
# 手动启动
llama-server --model qwen2.5-coder-7b.Q4_K_M.gguf --port 8080 --ctx-size 32768
```

插件配置：
- 后端：`LLAMA_CPP`
- Server URL：`http://127.0.0.1:8080`
- 点击「测试连接」确认

#### 路径二：代码补全 + RAG 增量索引

补全 server 和 embedding server 独立运行在不同端口，互不干扰：

```bash
# 终端 1：补全 server（端口 8080）
llama-server --model qwen2.5-coder-7b.Q4_K_M.gguf --port 8080 --ctx-size 32768

# 终端 2：embedding server（端口 8089，自动启动时无需手动执行）
llama-server --model bge-small-en-v1.5-q8_0.gguf --embedding --port 8089 --host 127.0.0.1
```

插件配置：
- 启用 RAG：✅
- 启用持续增量索引：✅
- 自动启动 embedding server：✅（插件内置 35MB GGUF 模型，自动提取并启动）

### llama-server 查找顺序

插件启动 embedding server 时，自动按以下顺序查找 `llama-server` 可执行文件：

1. **启动脚本同目录** — 如果配置了启动脚本，优先查找脚本所在目录
2. **启动脚本的 `cd` 工作目录** — 解析 `.bat`/`.cmd` 中的 `cd /d`、`chdir`、`pushd` 指令，找到对应目录
3. **系统 PATH** — 最后在 `PATH` 环境变量中查找

无需手动指定路径，也无需复制 llama-server 到特定位置。

### 大模型启停脚本（可选）

如果希望从 IDE 状态栏一键启停大模型，可以配置启停脚本路径。

#### 启动脚本（start.bat 示例）

```batch
@echo off
start "llama-server" /B llama-server ^
  --model C:\models\qwen2.5-coder-7b.Q4_K_M.gguf ^
  --port 8080 ^
  --ctx-size 32768 ^
  --temp 0.2
```

关键点：
- 使用 `start` 或 `&` 让脚本在后台运行，不阻塞 IDE
- 路径建议用绝对路径，避免工作目录问题
- 保存为 ANSI 编码（插件会自动处理编码问题）

#### 停止脚本（stop.bat 示例）

```batch
@echo off
taskkill /IM llama-server.exe /F
```

#### 配置步骤

1. 设置页 → 大模型启停脚本
2. 启动脚本：选择你的 `start.bat` 或 `start.sh`
3. 停止脚本：选择你的 `stop.bat` 或 `stop.sh`
4. 点击「测试连接」确认 server 可用

配置后，状态栏点击连接图标会显示「启动大模型」/「停止大模型」选项。

### Embedding server 自动启动

RAG 功能启用后，插件会自动管理 embedding server 的生命周期：

- **首次启动**：从插件 classpath 提取内置 `bge-small-en-v1.5-q8_0.gguf`（35MB）到 `{IDE 系统目录}/llmidea-rag/`，然后启动 `llama-server --embedding --port 8089`
- **后续启动**：模型文件已存在则直接使用，无需重新提取
- **端口变更**：修改设置页的 Embedding 端口后，旧进程自动停止
- **自动停止**：项目关闭时不自动停止（可复用），IDE 退出时由操作系统清理

> 注意：embedding server 需要系统 PATH 中有 `llama-server` 可执行文件。如果找不到，插件会提示「未找到 llama-server 可执行文件」，此时需将 llama.cpp 构建目录加入 PATH，或配置启动脚本（插件会从脚本同目录查找）。

### 验证启动

配置完成后，在设置页点击「测试连接」：

- ✅ 成功：显示「已连接：http://127.0.0.1:8080」
- ❌ 失败：显示具体原因（服务器未启动 / 端口不对 / HTTP 错误等）

状态栏也会实时反映连接状态（见[连接状态与排错](#连接状态与排错)）。

---

## 后端配置

### 本地 llama.cpp

插件需要一个运行中的 llama-server，提供 `/completion` 和 `/health` 端点。

#### 推荐模型

- **Qwen2.5-Coder 7B Base** — 原生 FIM（Fill-in-the-Middle）训练，适合代码补全
- 其他支持 FIM 的模型也可（需兼容 `<|fim_prefix|>`/`<|fim_suffix|>`/`<|fim_middle|>` 格式）

#### 启动命令示例

```bash
llama-server \
  --model qwen2.5-coder-7b.Q4_K_M.gguf \
  --host 127.0.0.1 \
  --port 8080 \
  --alias qwen-7b-coder \
  --ctx-size 32768 \
  --temp 0.0
```

关键参数：

- `--ctx-size`：模型上下文窗口大小，需 ≥ 插件设置的 `Context chars`（默认 28000）
- `--temp 0.0`：inline 补全建议确定性输出
- `--port 8080`：与插件默认 Server URL 一致

启动后访问 `http://127.0.0.1:8080/health`，返回 `{"status":"ok"}` 即正常。

#### 大模型启停脚本

设置页可配置启停脚本路径（支持 `.bat`/`.cmd`/`.ps1`/`.sh`）。配置后可在状态栏一键启停：

- 启动脚本：后台运行，不等待退出
- 停止脚本：等待退出（带 10s 超时）

Windows `.bat` 脚本会自动处理编码问题，绕开 cmd.exe 的 OEM 编码限制。

### DeepSeek API

除了本地 llama.cpp，插件还支持 DeepSeek 官方 FIM API 作为云端补全后端。

#### 配置步骤

1. 在 [DeepSeek 平台](https://platform.deepseek.com/) 注册并创建 API Key
2. 打开 `Settings` → `Tools` → `LLM Idea Completion`
3. **后端** 选择 `DEEPSEEK_API`
4. **API Key** 填入你的 key（通过系统 keystore 安全存储，不会落盘到 XML）
5. **API Base URL** 保持默认 `https://api.deepseek.com`
6. **API 模型** 保持默认 `deepseek-v4-flash`（便宜）或改为 `deepseek-v4-pro`（更强，3 倍价）
7. 点击「测试连接」确认可用

#### API Key 安全

- API Key 通过 IntelliJ 的 `PasswordSafe` 存储
- Windows：走 Credential Manager
- macOS：走 Keychain
- 不会出现在 `llm-idea-completion.xml` 配置文件中

#### 模型选择

| 模型 | 价格（输入/输出，每百万 token） | 特点 |
|------|-------------------------------|------|
| `deepseek-v4-flash` | $0.14 / $0.28 | 便宜，补全够用 |
| `deepseek-v4-pro` | $0.435 / $0.87 | 3 倍价，推理更强 |

#### 限制

- DeepSeek API 模式暂不支持流式补全（即使开启「流式补全」也会走非流式路径）
- 切换后端后需重新「测试连接」

---

## 使用补全

### 自动触发

打字时自动请求（需开启"打字时自动触发"）。防抖 300ms 后发请求，灰色文本浮现。

### 手动触发

| 快捷键 | 功能 |
|--------|------|
| `Alt+\` | 请求新建议（无论是否有 ghost text） |
| `Tab` | 接受当前 ghost text |
| `Esc` | 取消/隐藏当前 ghost text |

`Alt+\` 的特点：

- **关闭自动触发后仍可用** — 适合"只在需要时手动补"的工作流
- **已显示建议时按 `Alt+\` 会刷新建议**，不会误接受旧建议
- **空文件可触发** — 配合语言元数据，能生成起始代码

### 失败提示

- **自动触发失败**：静默，不打扰。连接状态在状态栏更新。
- **手动触发失败**：弹一次气球通知，说明原因（服务器离线 / HTTP 5xx 等）。

### 补全模式

| 模式 | stop 序列 | 行为 |
|------|-----------|------|
| `SINGLE_LINE` | `\n` | 遇到第一个换行即停，只补当前行 |
| `MULTI_LINE`（默认） | 无文本 stop | 依赖 FIM 自然回环 + 最大行数兜底 |

选择建议：

- **SINGLE_LINE**：写函数体内的单行语句，不想让模型"自由发挥"补整块
- **MULTI_LINE**：补整个函数/类定义、补多行 if-else 块

### 结果清洗

插件自动清洗补全结果：

- 去除 `<|fim_prefix|>` 等 Qwen FIM 特殊 token
- 去除 Markdown 围栏（` ``` `）
- 去除 NUL 等控制字符
- 计算与光标后已有文本的最长安全重叠并去重
- 保留前导缩进
- 按最大行数截断

---

## 设置项参考

Settings → Tools → LLM Idea Completion：

### 连接

| 字段 | 默认值 | 说明 |
|------|--------|------|
| 后端 | `LLAMA_CPP` | LLAMA_CPP（本地）/ DEEPSEEK_API（云端） |
| Server URL | `http://127.0.0.1:8080` | llama.cpp server 地址 |
| API Key | （空） | DeepSeek API Key（走系统 keystore） |
| API Base URL | `https://api.deepseek.com` | DeepSeek API 地址 |
| API 模型 | `deepseek-v4-flash` | DeepSeek 模型名 |
| Model alias | `qwen-7b-coder` | 仅显示用 |
| Model variant | `base` | base / instruct |

### 生成参数

| 字段 | 默认值 | 范围 | 说明 |
|------|--------|------|------|
| Temperature | `0.2` | 0.0–2.0 | 采样温度，0 = 确定性，0.1~0.2 适合补全 |
| n_predict | `128` | 1–4096 | 最大生成 token 数 |

### 触发行为

| 字段 | 默认值 | 说明 |
|------|--------|------|
| 启用 LLM 补全（总开关） | ✅ | 关闭后不请求任何补全（含手动） |
| 打字时自动触发 | ✅ | 关闭后只能用 `Alt+\` 手动触发 |
| Debounce（ms） | `300` | 自动触发防抖间隔 |

### 上下文预算（字符数）

| 字段 | 默认值 | 说明 |
|------|--------|------|
| Prefix chars | `6000` | 光标前保留末尾字符数 |
| Suffix chars | `2000` | 光标后保留开头字符数 |
| Context chars | `28000` | 模型上下文窗口，需 ≤ llama-server `--ctx-size` |
| Max file chars | `200000` | 超过此大小的文件跳过补全 |
| Disabled languages | （空） | 逗号分隔语言 ID，如 `markdown,text` |

### 补全模式

| 字段 | 默认值 | 说明 |
|------|--------|------|
| Completion mode | `MULTI_LINE` | SINGLE_LINE / MULTI_LINE |
| Max new lines | `64` | 补全结果最大行数 |
| 文件元信息 | ✅ | 在 prompt 中加入文件名/语言 ID |
| Prompt 缓存 | ❌ | llama.cpp cache_prompt（连续请求命中率高） |
| 流式补全 | ❌ | SSE 逐 token 渐进展示，降低首字延迟 |

### 跨文件上下文

| 字段 | 默认值 | 说明 |
|------|--------|------|
| Cross-file context | `NONE` | NONE / IMPORTS；符号检索由 Code Graph 提供 |
| Cross-file max chars | `2000` | 跨文件片段总字符上限 |

### AST 代码图

| 字段 | 默认值 | 说明 |
|------|--------|------|
| 启用代码图 | ❌ | 开启后按文件解析 AST 构建符号调用图 |
| 图上下文字符上限 | `1500` | 相关符号格式化后注入 prompt 的字符上限 |

### RAG

| 字段 | 默认值 | 说明 |
|------|--------|------|
| 启用 RAG | ❌ | 开启后向量化索引项目代码，检索相关代码片段 |
| 持续增量索引 | ❌ | 项目打开时从 SQLite 预热到内存，自动索引变化文件 |
| Embedding 服务端口 | `8089` | 内嵌 bge-small 模型推理端口 |
| 自动启动 embedding server | ✅ | 插件内置 GGUF 模型，首次使用时自动启动 |
| 检索结果数（topK） | `5` | 每次检索返回的代码块数 |
| RAG 上下文字符上限 | `2000` | RAG 结果注入 prompt 的字符上限 |

---

## RAG 增量索引

### 概述

RAG（检索增强生成）将项目代码向量化存储，补全时检索相关代码片段作为上下文，帮助模型理解当前文件之外的代码。

### 架构

```
SQLite 持久化索引
        → 项目启动预热到内存
InMemoryVectorIndex（内存向量索引）
        → 补全查询只读内存，不访问 SQLite
RAG 上下文缓存
        → LlamaCompletionProvider 热路径
```

### 启动流程

1. 项目打开 → 注册 VFS 文件变化监听器
2. 打开 SQLite 数据库 → 执行 schema 迁移 → 校验 embedding profile 和向量维度
3. 加载有效代码块和向量到 `InMemoryVectorIndex`
4. 状态切换为 READY
5. 开启持续增量索引时，扫描 content roots 并与文件清单比较
6. 大小和修改时间未变化的文件直接跳过，不读取 PSI 或请求 embedding

**数据库预热不需要 embedding server。** 只有发现新增或变化的代码块时才启动服务。

### 增量判断

每个文件按以下顺序判断：

```
size + modifiedAt 相同
        → 完全跳过（不读取文件内容）

元数据变化
        → 读取源码并计算 SHA-256

contentHash 相同
        → 只更新文件元数据（不重新 embedding）

contentHash 不同
        → 重新分块
        → 按 chunk codeHash 复用旧向量
        → 只生成缺失向量
```

文件更新采用 all-or-nothing 语义。任意新 chunk embedding 失败时保留完整旧文件索引，不会提交部分结果。

### 文件变化监听

- 普通内容变化按路径合并，750ms 后只索引受影响文件
- 删除、移动和重命名触发项目清单 reconcile
- 删除文件会同时删除 SQLite、内存文件段和 RAG 查询缓存
- 项目扫描使用 `ProjectFileIndex.iterateContent`，自动跳过 excluded、build 和 library 目录

### 补全热路径

补全请求只读取已有格式化 RAG 缓存：

```
LlamaCompletionProvider
        → O(1) 读取缓存
        → 非阻塞提交 prefetch
        → 立即请求代码补全模型
```

后台 prefetch 延迟 500ms 执行，优先让代码补全进入模型请求阶段。第一次没有缓存时普通补全不等待 RAG；结果供后续补全使用。

### 优先级调度

```
本地代码补全 > RAG 查询 embedding > 批量索引 embedding
```

存在活跃代码补全或等待中的 RAG 查询时，不会启动新的索引 embedding。

### 构建项目缓存

设置页「构建项目缓存」按钮一次生成 RAG 代码块和 Code Graph。两者持久化在同一
SQLite 项目缓存中；构建后，保存文件会触发 750ms 合并增量更新，删除、移动、
重命名和 Git 批量切换会自动执行项目校准。Embedding 暂时不可用时，Graph 仍会提交。

### 失败降级

| 故障 | 行为 |
|------|------|
| SQLite 预热失败 | RAG 状态置 ERROR，普通补全继续 |
| embedding server 离线 | 保留旧索引，后台稍后重试 |
| 单个 chunk 失败 | 整个文件不提交，保留旧文件版本 |
| 非法或混合维度向量 | 拒绝加载/写入，对应文件等待重建 |
| 项目关闭 | 取消索引和查询任务，释放内存缓存 |

---

## AST 代码图

### 概述

代码图通过 Tree-sitter 解析源代码 AST，构建符号表与调用/继承边。图谱随项目缓存
持久化，打开项目时从 SQLite 预热；未保存文档使用内存覆盖层，不写入磁盘。

### 支持的语言

Tree-sitter JNI 原生解析 30+ 语言，原生库未就绪时走正则退化提取。

### 启用方式

普通设置页勾选「使用项目上下文」并点击「构建项目缓存」。开发者设置可单独调整图上下文字符上限。

### 工作原理

1. 首次构建时，每个文件只解析一次 AST，同时产出 RAG chunks 与 Graph
2. 保存文件时只替换该文件的缓存；删除/移动/批量变更执行清理或校准
3. 补全时定位光标所在方法或类，双向 BFS 递归最多 5 层并检测循环
4. 从内存代码块倒排表取得对应代码，与 RAG 相似结果合并打分、去重
5. 按上下文预算注入 prompt；热路径不访问 SQLite、不调用 PSI resolve

---

## 跨文件上下文

### 两种模式

| 模式 | 收集内容 | 性能影响 | 隐私范围 |
|------|---------|---------|---------|
| `NONE` | 不收集 | 无 | 无 |
| `IMPORTS` | 当前文件的 import 语句文本 | 极低（单文件 PSI 遍历） | import 语句 |

### IMPORTS 模式

收集当前文件所有 import 语句，格式化后插入 prompt。模型能看到当前文件依赖了哪些类型，补全时能引用正确的包名。

适合：多包项目，模型不知道当前文件能用哪些类型。

旧版 `SYMBOLS` 模式已合并进 Code Graph。加载旧配置时会迁移为
`IMPORTS + Code Graph`，不再在每次补全时同步执行跨文件 PSI resolve。

### 预算分配

跨文件上下文优先从总上下文预算扣除：

```
总预算 = contextChars - nPredict 预留
跨文件 ≤ crossFileMaxChars（从总预算优先扣）
prefix ≤ prefixChars（余量）
suffix ≤ suffixChars（余量）
```

### 隐私提醒

**跨文件代码会发送到 Server URL。** 本地 server（`127.0.0.1`）无隐私风险；远程 server 需确认你能接受相关代码片段发送到该服务器。

---

## 连接状态与排错

### 状态栏

IDE 右下角状态栏显示连接状态：

| 图标 | 状态 | 含义 |
|------|------|------|
| `Llama …` | UNKNOWN | 初始 / 未探活 |
| `Llama ⟳` | CONNECTING | 正在探活 |
| `Llama ✓` | READY | 服务器可用 |
| `Llama ✗` | OFFLINE | 连不上 / 超时 |
| `Llama ⚠` | ERROR | 协议错误 / HTTP 5xx |

点击状态栏图标：

- OFFLINE / ERROR 状态：解除熔断并重新探活
- 其他状态：打开设置页

### 熔断机制

连续失败 3 次后开启熔断：

- 自动触发在熔断期内不发请求（避免离线时每次打字都尝试）
- 指数退避：2s → 4s → 8s → ... → 上限 60s
- 手动触发、配置变更、「测试连接」按钮都会**立即解除熔断**

### 大模型启停

状态栏支持一键启停大模型（需提前配置启停脚本路径）：

- 点击状态栏 → 选择「启动大模型」或「停止大模型」
- 启动脚本后台运行，不等待退出
- 停止脚本等待退出（带 10s 超时）

### 排错清单

| 症状 | 检查 |
|------|------|
| 状态栏显示 `Llama ✗` | llama-server 是否启动？端口对不对？ |
| 手动触发弹「HTTP 500」 | 模型文件是否损坏？ctx-size 够不够？ |
| 补全结果包含特殊 token | 模型是否支持 Qwen FIM 格式？ |
| 补全很慢 | n_predict 是否过大？模型是否量化过低？ |
| 大文件无补全 | 文件是否超过 Max file chars（默认 200000）？ |
| RAG 不工作 | embedding server 是否启动？端口 8089 是否被占用？ |
| 代码图不工作 | 是否启用了代码图？原生库是否已加载？ |

---

## 常见问题

### Q: 补全结果包含 `<|fim_prefix|>` 等特殊标记？

A: 插件有清洗器自动去除 Qwen FIM 特殊 token、Markdown 围栏、NUL 等控制字符。如果仍出现，说明模型输出了未知的特殊 token 格式，清洗器已覆盖 `<|...|>` 模式，但极少数模型可能用不同格式。

### Q: 补全结果和右侧已有代码重复？

A: 清洗器会做 suffix 重叠去重——计算补全尾部与光标后已有文本的最长安全重叠并删除。如果仍有重复，可能重叠长度超过 256 字符上限（去重搜索范围限制）。

### Q: 大文件没有补全？

A: 文件超过 `Max file chars`（默认 200000 字符）时跳过。可在设置页调大，但注意大文件会拖慢。

### Q: 旧请求拖慢新请求？

A: 不会。HTTP 请求是真正可取消的——新输入会立即取消旧请求（协程取消 + Future.cancel），旧推理不会继续占用 server 槽位。

### Q: 旧文档版本的响应会覆盖新内容吗？

A: 不会。请求前记录文档 modification stamp，响应返回后只在 stamp 仍匹配时展示，晚到的响应被丢弃。

### Q: 关闭自动触发后还能用补全吗？

A: 能。关闭「打字时自动触发」后，`Alt+\` 仍可手动请求新建议。

### Q: 多个 inline completion 插件能共存吗？

A: 可以。IntelliJ 平台支持多个 inline completion provider，会依次尝试。本插件按「先到先得」原则，与其他 provider（如 JetBrains AI Assistant）不冲突。

### Q: RAG 启动后没有反应？

A: 首次启动需要 embedding server 在线。确认 `http://127.0.0.1:8089/health` 可访问。如果数据库中有旧索引，即使 server 离线也能从 SQLite 预热到内存。

### Q: 如何完全禁用插件？

A: 设置页取消勾选「启用 LLM 补全（总开关）」。或直接在 Plugins 页禁用插件。

### Q: 配置文件在哪？

A: `<IDE config>/llm-idea-completion.xml`（`%APPDATA%\JetBrains\IDE-version\` 下）。损坏的配置会自动规范化到合法值。

---

## 键盘快捷键

| 快捷键 | 操作 |
|--------|------|
| `Alt+\` | 手动请求补全 |
| `Tab` | 接受 ghost text |
| `Esc` | 取消/隐藏 ghost text |

`Alt+\` 可在 IDE 的 Keymap 设置中重新绑定（搜索 `Trigger LLM Completion`）。

---

## 技术架构（简要）

```
用户打字 / Alt+\
    ↓
LlamaCompletionProvider（防抖 + 范围检查 + 语言门禁）
    ↓
LlamaConnectionService（熔断 + 状态机 + 按 backend 路由）
    │
    ├── LLAMA_CPP:
    │   FimPromptBuilder（Qwen FIM prompt）
    │   + ContextTruncator（行边界截断）
    │   + CrossFileContextGatherer（跨文件上下文）
    │   + AST 代码图（BFS 相关符号）
    │   + RAG 检索结果（格式化缓存）
    │   → LlamaClient（POST /completion，可取消，可选 SSE 流式）
    │
    └── DEEPSEEK_API:
        OpenAiFimClient（POST /beta/completions，Authorization: Bearer）
    ↓
CompletionSanitizer（去特殊 token / 控制字符 / suffix 去重 / 行数上限）
    ↓
InlineCompletionSuggestion.withFlow（ghost text 渐进或一次性展示）
```

核心链路保证：

- **手动触发可靠** — `Alt+\` 走 `ACTION_CALL_INLINE_COMPLETION`，不误接受旧建议
- **HTTP 真正可取消** — `sendAsync` + `suspendCancellableCoroutine`，协程取消同步 cancel Future
- **旧响应不污染新文档** — modification stamp 校验
- **非法配置无法应用** — 全字段校验 + 原子写回
- **结果清洗** — 特殊 token / 围栏 / 控制字符 / suffix 重叠全部处理
- **服务器离线可区分** — 状态机 + 熔断 + 状态栏 + 手动失败气球
- **RAG 热路径零 SQLite** — 内存向量索引，后台增量更新
- **优先级调度** — 补全 > 查询 > 索引
