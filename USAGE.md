# LLM Idea Completion 使用文档

基于本地 llama.cpp server 的 JetBrains IDE 内联代码补全插件。

## 目录

- [快速开始](#快速开始)
- [安装插件](#安装插件)
- [启动 llama.cpp server](#启动-llamacpp-server)
- [配置插件](#配置插件)
- [使用补全](#使用补全)
- [连接状态与排错](#连接状态与排错)
- [完整设置项参考](#完整设置项参考)
- [多行补全](#多行补全)
- [语言元数据与空文件补全](#语言元数据与空文件补全)
- [Prompt Cache](#prompt-cache)
- [流式补全](#流式补全)
- [跨文件上下文](#跨文件上下文)
- [常见问题](#常见问题)

---

## 快速开始

三步上手:

1. 安装插件 ZIP(见下文)
2. 启动本地 llama-server(Qwen2.5-Coder 7B 推荐)
3. 在 IDE 中打开任意代码文件开始打字,灰色 ghost text 即补全建议,`Tab` 接受

---

## 安装插件

### 方式一:从磁盘安装 ZIP

1. 获取 `idea-completion-plugin-0.1.0.zip`(位于 `build/distributions/`)
2. IDE → `File` → `Settings` (Windows) / `Preferences` (macOS)
3. 左侧选 `Plugins` → 顶部齿轮图标 → `Install Plugin from Disk...`
4. 选择 ZIP 文件 → 重启 IDE

### 方式二:从源码构建

```powershell
git clone <repo>
cd idea-completion-plugin
.\gradlew.bat build       # 编译 + 测试
.\gradlew.bat buildPlugin # 打包到 build/distributions/
```

要求:JDK 17,Gradle 8.10.2(仓库自带 wrapper)。

---

## 启动 llama.cpp server

插件需要一个运行中的 llama-server,提供 `/completion` 和 `/health` 端点。

### 推荐模型

- **Qwen2.5-Coder 7B Base** — 支持 FIM(Fill-in-the-Middle),适合代码补全
- 其他支持 FIM 的模型也可(需兼容 `<|fim_prefix|>`/`<|fim_suffix|>`/`<|fim_middle|>` 格式)

### 启动命令示例

```bash
llama-server \
  --model qwen2.5-coder-7b.Q4_K_M.gguf \
  --host 127.0.0.1 \
  --port 8080 \
  --alias qwen-7b-coder \
  --ctx-size 32768 \
  --temp 0.0
```

关键参数:
- `--ctx-size`:模型上下文窗口大小,需 ≥ 插件设置的 `Context chars`(默认 28000)
- `--temp 0.0`:inline 补全建议确定性输出
- `--port 8080`:与插件默认 Server URL 一致

启动后访问 `http://127.0.0.1:8080/health`,返回 `{"status":"ok"}` 即正常。

---

## 使用 DeepSeek API(第五阶段)

除了本地 llama.cpp,插件还支持 DeepSeek 官方 FIM API 作为云端补全后端。

### 为什么用 DeepSeek API

- 本地 7B 模型在"看后文反推变量名"等推理场景能力有限
- DeepSeek 的 671B MoE 模型代码推理能力远超 7B,补全质量显著更好
- flash 模型每天约 ¥1.4,每月约 ¥40

### 配置步骤

1. 在 [DeepSeek 平台](https://platform.deepseek.com/) 注册并创建 API Key
2. 打开 `Settings` → `Tools` → `LLM Idea Completion`
3. **后端** 选择 `DEEPSEEK_API`
4. **API Key** 填入你的 key(通过系统 keystore 安全存储,不会落盘到 XML)
5. **API Base URL** 保持默认 `https://api.deepseek.com`
6. **API 模型** 保持默认 `deepseek-v4-flash`(便宜)或改为 `deepseek-v4-pro`(更强,3 倍价)
7. 点击「测试连接」确认可用

### API Key 安全

- API Key 通过 IntelliJ 的 `PasswordSafe` 存储
- Windows: 走 Credential Manager
- macOS: 走 Keychain
- 不会出现在 `llm-idea-completion.xml` 配置文件中

### 模型选择

| 模型 | 价格(输入/输出,每百万 token) | 特点 |
|---|---|---|
| `deepseek-v4-flash` | $0.14 / $0.28 | 便宜,补全够用 |
| `deepseek-v4-pro` | $0.435 / $0.87 | 3 倍价,推理更强 |

> ⚠️ `deepseek-chat` 将于 2026/07/24 下线,不要使用。

### 限制

- DeepSeek API 模式暂不支持流式补全(即使开启「流式补全」也会走非流式路径)
- DeepSeek FIM 仅支持 Non-thinking 模式(补全场景本就该快,不影响)
- 切换后端后需重新「测试连接」

---

## 配置插件

IDE → `File` → `Settings` → `Tools` → `LLM Idea Completion`

![设置页结构]

### 必填项

| 字段 | 说明 | 默认值 |
|---|---|---|
| Server URL | llama-server 地址 | `http://127.0.0.1:8080` |
| Temperature | 生成温度,0 = 确定性 | `0.0` |
| n_predict | 最大生成 token 数 | `64` |

### 触发开关

| 字段 | 说明 | 默认值 |
|---|---|---|
| 启用 LLM 补全(总开关) | 关闭后不请求任何补全(含手动) | ✅ 开 |
| 打字时自动触发补全 | 关闭后只能用 `Alt+\` 手动触发 | ✅ 开 |
| Debounce (ms) | 自动触发防抖间隔 | `300` |

### 测试连接

设置页有"测试连接"按钮:
- 先校验当前表单配置(URL/数字范围等)
- 后台探活 `/health`
- 成功显示"已连接",失败显示具体原因(服务器未启动 / HTTP 错误等)

---

## 使用补全

### 自动触发

打字时自动请求(需开启"打字时自动触发")。防抖 300ms 后发请求,灰色文本浮现。

### 手动触发

| 快捷键 | 功能 |
|---|---|
| `Alt+\` | 请求新建议(无论是否有 ghost text) |
| `Tab` | 接受当前 ghost text |
| `Esc` | 取消/隐藏当前 ghost text |

`Alt+\` 的特点:
- **关闭自动触发后仍可用** — 适合"只在需要时手动补"的工作流
- **已显示建议时按 `Alt+\` 会刷新建议**,不会误接受旧建议
- **空文件可触发** — 配合语言元数据,能生成起始代码

### 失败提示

- **自动触发失败**:静默,不打扰。连接状态在状态栏更新。
- **手动触发失败**:弹一次气球通知,说明原因(服务器离线 / HTTP 5xx 等)。

---

## 连接状态与排错

### 状态栏

IDE 右下角状态栏显示连接状态:

| 图标 | 状态 | 含义 |
|---|---|---|
| `Llama …` | UNKNOWN | 初始 / 未探活 |
| `Llama ⟳` | CONNECTING | 正在探活 |
| `Llama ✓` | READY | 服务器可用 |
| `Llama ✗` | OFFLINE | 连不上 / 超时 |
| `Llama ⚠` | ERROR | 协议错误 / HTTP 5xx |

点击状态栏图标:
- OFFLINE / ERROR 状态:解除熔断并重新探活
- 其他状态:打开设置页

### 熔断机制

连续失败 3 次后开启熔断:
- 自动触发在熔断期内不发请求(避免离线时每次打字都尝试)
- 指数退避:2s → 4s → 8s → ... → 上限 60s
- 手动触发、配置变更、"测试连接"按钮都会**立即解除熔断**

### 排错清单

| 症状 | 检查 |
|---|---|
| 状态栏显示 `Llama ✗` | llama-server 是否启动?端口对不对? |
| 手动触发弹"HTTP 500" | 模型文件是否损坏?ctx-size 够不够? |
| 补全结果包含特殊 token | 模型是否支持 Qwen FIM 格式? |
| 补全很慢 | n_predict 是否过大?模型是否量化过低? |
| 大文件无补全 | 文件是否超过 Max file chars(默认 200000)? |

---

## 完整设置项参考

### 连接

| 字段 | 默认值 | 范围 | 说明 |
|---|---|---|---|
| 后端 | `LLAMA_CPP` | LLAMA_CPP / DEEPSEEK_API | 选择本地 llama.cpp 或云端 DeepSeek API |
| API Key | (空) | 任意 | DEEPSEEK_API 模式必填,走系统 keystore 存储 |
| API Base URL | `https://api.deepseek.com` | http(s) 绝对地址 | DEEPSEEK_API 模式的 API 地址 |
| API 模型 | `deepseek-v4-flash` | 任意 | DEEPSEEK_API 模式使用的模型名 |
| Server URL | `http://127.0.0.1:8080` | http(s) 绝对地址 | LLAMA_CPP 模式的 llama-server 地址 |
| Model alias | `qwen-7b-coder` | 任意 | 仅显示用,不发请求 |
| Model variant | `base` | base/instruct | 仅显示用 |

### 生成参数

| 字段 | 默认值 | 范围 | 说明 |
|---|---|---|---|
| Temperature | `0.2` | 0.0–2.0 | 采样温度,0 = 确定性,0.1~0.2 适合补全 |
| n_predict | `128` | 1–4096 | 最大生成 token 数 |

### 触发行为

| 字段 | 默认值 | 范围 | 说明 |
|---|---|---|---|
| Debounce (ms) | `300` | 0–60000 | 自动触发防抖 |
| 启用 LLM 补全(总开关) | ✅ | bool | 关闭后完全不补全 |
| 打字时自动触发补全 | ✅ | bool | 关闭后只能手动 `Alt+\` |

### Context 预算(按字符计,非 token)

| 字段 | 默认值 | 说明 |
|---|---|---|
| Prefix chars | `6000` | 光标前保留末尾字符数 |
| Suffix chars | `2000` | 光标后保留开头字符数 |
| Context chars (n_ctx) | `28000` | 模型上下文窗口,需 ≤ llama-server `--ctx-size` |

> 注意:所有字符数按 UTF-16 char 单元计算,非真实 token。4 字符 ≈ 1 token 近似。
> 实际预算保证:`prefixChars + suffixChars ≤ contextChars - nPredict 预留`。

### 范围

| 字段 | 默认值 | 说明 |
|---|---|---|
| Max file chars | `200000` | 超过此大小的文件跳过补全 |
| Disabled languages | (空) | 逗号分隔语言 ID,如 `markdown,text` |

### 补全模式(第四阶段)

| 字段 | 默认值 | 范围 | 说明 |
|---|---|---|---|
| Completion mode | `MULTI_LINE` | SINGLE_LINE / MULTI_LINE | 见[多行补全](#多行补全) |
| Max new lines | `64` | 1–500 | 补全结果最大行数 |
| 文件元信息 | ✅ | bool | 见[语言元数据](#语言元数据与空文件补全) |
| Prompt 缓存 | ❌ | bool | 见[Prompt Cache](#prompt-cache) |
| 流式补全 | ❌ | bool | 见[流式补全](#流式补全) |

### 跨文件上下文(第四阶段)

| 字段 | 默认值 | 范围 | 说明 |
|---|---|---|---|
| Cross-file context | `NONE` | NONE/IMPORTS/SYMBOLS | 见[跨文件上下文](#跨文件上下文) |
| Cross-file max chars | `2000` | 0–20000 | 跨文件片段总字符上限 |

---

## 多行补全

### 两种模式

| 模式 | stop 序列 | 行为 |
|---|---|---|
| `SINGLE_LINE` | `\n` | 遇到第一个换行即停,只补当前行 |
| `MULTI_LINE` | `\n\n` | 遇到双换行(空行)才停,可补多行块 |

### 选择建议

- **SINGLE_LINE**:写函数体内的单行语句,不想让模型"自由发挥"补整块
- **MULTI_LINE**:补整个函数/类定义、补多行 if-else 块

### Max new lines

无论哪种模式,补全结果行数上限由 `Max new lines` 控制(默认 64)。超出部分被截断,防止异常长响应。

### 与 n_predict 的关系

`n_predict`(token 上限)和 `Max new lines`(行数上限)叠加生效:
- n_predict 到了先停 → 行数可能少于 max new lines
- 行数到了先停 → token 可能少于 n_predict

---

## 语言元数据与空文件补全

### 语言元数据

开启"文件元信息"后,FIM prompt 会加入一行注释告诉模型当前文件信息:

```text
<|fim_prefix|># Main.kt (kotlin)
fun main() {|<|fim_suffix|>}<|fim_middle|>
```

模型看到文件名和语言 ID,能更精准地生成符合该语言语法的代码。

### 空文件补全

新建空文件时:
- **手动触发(`Alt+\`)**:即使前后都空,也会发一个只含元数据的 prompt,模型能生成起始代码(如 `fun main()`、`package` 声明等)
- **自动触发(打字)**:仍跳过空文件,避免每次点到空文件都发请求

### 关闭元数据

如果你的模型对注释敏感(可能把 `# Main.kt` 当成代码),可在设置页关闭。

---

## Prompt Cache

### 作用

开启后请求中发送 `cache_prompt: true`,llama-server 会复用上一次 prompt 前缀的 KV cache,只计算新增 token。

inline 补全场景下连续请求高度相似(每次打字只多一个字符),命中率极高,**首字延迟显著降低**。

### 何时开启

✅ 推荐:
- 单文件长时间编辑(连续打字,前缀几乎不变)
- 本地 server,缓存命中无网络开销

❌ 不推荐:
- 多文件频繁切换(不同文件 prompt 互相覆盖缓存,命中率低)
- 远程 server 且缓存空间有限

### 注意

- 不同文件的 prompt 前缀不同 → server 自动判断缓存未命中,不会错误复用
- server 不支持 `cache_prompt` 参数时静默忽略,不会报错

---

## 流式补全

### 作用

开启后用 SSE 流式响应,逐 token 推送到 ghost text,**首字出现更快**。

非流式:等完整响应返回才显示 → 大块补全时用户要等几百毫秒才看到任何东西。
流式:第一个 token 生成立即显示 → 用户能更早判断是否接受。

### 开启方式

设置页勾选"流式补全"。

### 技术细节

- 用 `InlineCompletionSuggestion.withFlow` 原生 API,IDE 渐进渲染 ghost text
- 流式过程中做轻量清洗(去特殊 token/控制字符),**不做** suffix 去重(去重只在最终结果做)
- 流结束时做一次完整清洗(含 suffix 去重、行数/字符上限),修正最终文本
- 取消:新输入触发新请求时,旧流式请求被取消,server 端推理停止

### 何时开启

✅ 推荐:
- 大 n_predict(如 256+),补全块较大,首字延迟明显
- 模型推理速度较慢,非流式等待时间可感知

❌ 不推荐:
- n_predict 很小(如 32),补全本身就是单 token,流式无优势
- 担心渐进显示分散注意力

### 已知限制

- 跨 chunk 的 FIM 特殊 token(如 `<|fim_` + `prefix|>` 分两次到达)会短暂显示未完整的 token,等完整后自动清除
- 需要在 `runIde` 中实际验证 IC 2023.3 对渐进 ghost text 的渲染行为

---

## 跨文件上下文

### 三种模式

| 模式 | 收集内容 | 性能影响 | 隐私范围 |
|---|---|---|---|
| `NONE` | 不收集 | 无 | 无 |
| `IMPORTS` | 当前文件的 import 语句文本 | 极低(单文件 PSI 遍历) | import 语句 |
| `SYMBOLS` | 光标位置符号引用的定义签名 | 中(跨文件 PSI 解析) | 引用类型的定义签名(几行) |

### IMPORTS 模式

收集当前文件所有 import 语句,格式化后插入 prompt:

```text
<|fim_prefix|># Main.kt (kotlin)
// imports:
import com.example.Foo
import com.example.Bar
fun main() {|<|fim_suffix|>}<|fim_middle|>
```

模型能看到当前文件依赖了哪些类型,补全时能引用正确的包名。

适合:多包项目,模型不知道当前文件能用哪些类型。

### SYMBOLS 模式

从光标位置向上查找符号引用(最多 5 层),解析到定义后提取定义所在文件的前 3 行(签名),格式化:

```text
<|fim_prefix|># Main.kt (kotlin)
// related symbols:
// from Foo.kt:
class Foo(val name: String)
// from Bar.kt:
fun process(foo: Foo): Result
<|fim_suffix|>...<|fim_middle|>
```

适合:补全 `user.` 时模型不知道 `user` 是什么类型,SYMBOLS 模式能把 `user` 的类定义发给模型。

### 预算分配

跨文件上下文优先从总上下文预算扣除:

```
总预算 = contextChars - nPredict 预留
跨文件 ≤ crossFileMaxChars(从总预算优先扣)
prefix ≤ prefixChars(余量)
suffix ≤ suffixChars(余量)
```

### 隐私提醒

⚠️ **跨文件代码会发送到 Server URL**。
- 本地 server(`127.0.0.1`):无隐私风险
- 远程 server:需确认你能接受相关代码片段发送到该服务器

设置页有明确警告标签。

### 性能注意

- 所有 PSI 操作在读取锁内完成,不阻塞 UI
- SYMBOLS 模式只查一层引用,不递归,避免预算膨胀和性能问题
- 跨文件片段总长度上限由 `Cross-file max chars` 控制(默认 2000)
- 大型项目首次解析可能稍慢,后续有 PSI 缓存

---

## 常见问题

### Q: 补全结果包含 `<|fim_prefix|>` 等特殊标记?

A: 插件有清洗器自动去除 Qwen FIM 特殊 token、Markdown 围栏、NUL 等控制字符。如果仍出现,说明模型输出了未知的特殊 token 格式,清洗器已覆盖 `<|...|>` 模式,但极少数模型可能用不同格式。

### Q: 补全结果和右侧已有代码重复?

A: 清洗器会做 suffix 重叠去重——计算补全尾部与光标后已有文本的最长安全重叠并删除。如果仍有重复,可能重叠长度超过 256 字符上限(去重搜索范围限制)。

### Q: 大文件没有补全?

A: 文件超过 `Max file chars`(默认 200000 字符)时跳过。可在设置页调大,但注意大文件会拖慢。

### Q: 旧请求拖慢新请求?

A: 不会。HTTP 请求是真正可取消的——新输入会立即取消旧请求(协程取消 + Future.cancel),旧推理不会继续占用 server 槽位。

### Q: 旧文档版本的响应会覆盖新内容吗?

A: 不会。请求前记录文档 modification stamp,响应返回后只在 stamp 仍匹配时展示,晚到的响应被丢弃。

### Q: 关闭自动触发后还能用补全吗?

A: 能。关闭"打字时自动触发"后,`Alt+\` 仍可手动请求新建议。

### Q: 多个 inline completion 插件能共存吗?

A: 可以。IntelliJ 平台支持多个 inline completion provider,会依次尝试。本插件按"先到先得"原则,与其他 provider(如 JetBrains AI Assistant)不冲突。

### Q: 配置文件在哪?

A: `<IDE config>/llm-idea-completion.xml`(`%APPDATA%\JetBrains\IDE-version\` 下)。损坏的配置会自动规范化到合法值。

### Q: 如何完全禁用插件?

A: 设置页取消勾选"启用 LLM 补全(总开关)"。或直接在 Plugins 页禁用插件。

---

## 键盘快捷键

| 快捷键 | 操作 |
|---|---|
| `Alt+\` | 手动请求补全 |
| `Tab` | 接受 ghost text |
| `Esc` | 取消/隐藏 ghost text |

`Alt+\` 可在 IDE 的 Keymap 设置中重新绑定(搜索 `Trigger LLM Completion`)。

---

## 技术架构(简要)

```
用户打字 / Alt+\
    ↓
LlamaCompletionProvider (防抖 + 范围检查)
    ↓
FimPromptBuilder (prefix/suffix 截断 + metadata + crossFile)
    ↓
LlamaConnectionService (熔断 + 状态机 + 日志)
    ↓
LlamaClient (POST /completion,可取消,可选 SSE 流式)
    ↓
CompletionSanitizer (去特殊 token / 控制字符 / suffix 去重 / 行数上限)
    ↓
InlineCompletionSuggestion.withFlow (ghost text 渐进或一次性展示)
```

核心链路保证:
- **手动触发可靠** — `Alt+\` 走 `ACTION_CALL_INLINE_COMPLETION`,不误接受旧建议
- **HTTP 真正可取消** — `sendAsync` + `suspendCancellableCoroutine`,协程取消同步 cancel Future
- **旧响应不污染新文档** — modification stamp 校验
- **非法配置无法应用** — 全字段校验 + 原子写回
- **结果清洗** — 特殊 token / 围栏 / 控制字符 / suffix 重叠全部处理
- **服务器离线可区分** — 状态机 + 熔断 + 状态栏 + 手动失败气球
