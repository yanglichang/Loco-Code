# 功能实现文档

按功能模块划分，逐一说明实现逻辑、关键设计决策和源码位置。

---

## 目录

1. [补全核心链路](#1-补全核心链路)
2. [双后端路由](#2-双后端路由)
3. [FIM Prompt 拼装](#3-fim-prompt-拼装)
4. [上下文预算与截断](#4-上下文预算与截断)
5. [跨文件上下文](#5-跨文件上下文)
6. [结果清洗](#6-结果清洗)
7. [流式补全](#7-流式补全)
8. [连接状态机与熔断](#8-连接状态机与熔断)
9. [状态栏 Widget](#9-状态栏-widget)
10. [配置持久化与校验](#10-配置持久化与校验)
11. [API Key 安全存储](#11-api-key-安全存储)
12. [手动触发动作](#12-手动触发动作)
13. [启停脚本](#13-启停脚本)
14. [语言范围过滤](#14-语言范围过滤)
15. [失败通知](#15-失败通知)

---

## 1. 补全核心链路

### 入口

`LlamaCompletionProvider` 继承 `DebouncedInlineCompletionProvider`（2023.3 API）。

- `src/main/kotlin/com/llmidea/completion/completion/LlamaCompletionProvider.kt`

### 流程

```
用户打字 / Alt+\
    ↓
LlamaCompletionProvider.isEnabled()  ── 总开关 / Power Save / 事件类型
    ↓
LlamaCompletionProvider.getSuggestionDebounced()  ── 防抖(自动触发)或立即(手动)
    ↓
    1. 范围检查: 总开关 enabled / 文件大小 maxFileChars / 语言黑名单 / Power Save
    2. 记录文档 modification stamp
    3. 取光标附近 CharSequence 视图 (subSequence, 不复制整文档)
    4. 构造文件元信息 metadata (FimPromptBuilder.buildMetadata)
    5. 收集跨文件上下文 (CrossFileContextGatherer.gather)
    6. 计算上下文预算 (FimPromptBuilder.effectiveCaps / effectiveCapsWithCrossFile)
    7. 按 completionMode 选择 stop tokens
    8. 构造 FimRequestData
    ↓
LlamaConnectionService.requestCompletion()  ── 按 backend 路由
    ↓
CompletionSanitizer.sanitize()  ── 清洗结果
    ↓
InlineCompletionSuggestion.withFlow  ── 展示 ghost text
```

### 关键设计决策

- **防抖 vs 手动**: `DebouncedInlineCompletionProvider` 自动处理。`DocumentChange` 事件走 `getDebounceDelay` 延时（默认 300ms），`DirectCall` 事件（Alt+\）跳过防抖。
- **文档版本校验**: 请求前记录 `document.modificationStamp`，响应返回后只有 stamp 匹配才展示，旧响应被丢弃。
- **空文件处理**: 手动触发（DirectCall）允许仅 metadata prompt，模型可生成起始代码；自动触发仍跳过空文件。

### 测试

- `src/test/kotlin/com/llmidea/completion/completion/LlamaClientHttpTest.kt` — 用 JDK 内置 HttpServer 做桩，覆盖 HTTP 200 / 空响应 / 400 / 429 / 500 / 超时 / 断连 / 取消。

---

## 2. 双后端路由

### 后端选择

`CompletionSettings.backend` 字段:
- `LLAMA_CPP` — 本地 llama.cpp server
- `DEEPSEEK_API` — 云端 DeepSeek FIM API

### 路由逻辑

`LlamaConnectionService` 根据 `settings.backend` 路由:

- `src/main/kotlin/com/llmidea/completion/conn/LlamaConnectionService.kt`

#### LLAMA_CPP 模式

```kotlin
// 拼 Qwen FIM prompt
val fimPrompt = FimPromptBuilder.build(
    prefix, suffix, effPrefix, effSuffix,
    metadata = data.metadata,
    allowMetadataOnly = data.allowMetadataOnly,
    crossFileContext = data.crossFileContext
)
// 发 POST /completion
client.complete(fimPrompt, data.params)
```

#### DEEPSEEK_API 模式

```kotlin
// metadata/crossFile prepend 到 prefix 前面
val fullPrefix = buildApiPrefix(prefix, metadata, crossFileContext)
// 发 POST /beta/completions，Authorization: Bearer {apiKey}
openAiClient.complete(fullPrefix, suffix, params, apiKey, apiBaseUrl, apiModel)
```

### 探活路由

- **LLAMA_CPP**: `LlamaClient.ping()` → `GET /health`
- **DEEPSEEK_API**: `OpenAiFimClient.ping()` → `GET /models`（带 auth header）

### 客户端实现

#### LlamaClient
- `src/main/kotlin/com/llmidea/completion/completion/LlamaClient.kt`
- 使用 `HttpClient.sendAsync()` + `CompletableFuture` + `suspendCancellableCoroutine`，协程取消时同步 `future.cancel(true)`，真正中止 HTTP 请求。
- 请求 DTO 包含 `samplers=["top_k","top_p","temperature"]`、`top_k=40`、`top_p=0.9`。
- `LlamaResponse` sealed interface 区分: `Ok` / `Empty` / `HttpError` / `ProtocolError` / `ConnectError`。

#### OpenAiFimClient
- `src/main/kotlin/com/llmidea/completion/completion/OpenAiFimClient.kt`
- 兼容 OpenAI completions 格式，请求 `/beta/completions`。
- 接口与 `LlamaClient` 返回相同的 `LlamaResponse`，复用 `ErrorClassifier` 和连接状态机。
- API key 由调用方从 `ApiKeyStore` 读取后传入，类本身不持有 key。

### 测试

- `src/test/kotlin/com/llmidea/completion/completion/OpenAiFimClientTest.kt` — JDK HttpServer 桩，覆盖 DeepSeek API 响应格式。
- `src/test/kotlin/com/llmidea/completion/completion/LlamaClientHttpTest.kt` — llama.cpp 响应格式覆盖。

---

## 3. FIM Prompt 拼装

### Qwen FIM 格式

```
<|fim_prefix|>{metadata}\n{crossFile}\n{prefix}<|fim_suffix|>{suffix}<|fim_middle|>
```

- `src/main/kotlin/com/llmidea/completion/completion/FimPromptBuilder.kt`

### 组件

| 部分 | 来源 | 说明 |
|------|------|------|
| `metadata` | `FimPromptBuilder.buildMetadata()` | 格式 `# Main.kt (kotlin)`，仅 `includeMetadata=true` 时插入 |
| `crossFile` | `CrossFileContextGatherer.gather()` | 仅 `crossFileContext != NONE` 时插入 |
| `prefix` | 光标前 `subSequence` | 经 `ContextTruncator.takePrefixTail` 截断 |
| `suffix` | 光标后 `subSequence` | 经 `ContextTruncator.takeSuffixHead` 截断 |

### 空文件处理

`allowMetadataOnly=true` 时，即使 prefix 和 suffix 都为空，只要 metadata 非空就生成最小 prompt（仅 metadata），用于手动触发空文件。

### 预算计算

```kotlin
// 无跨文件上下文
fun effectiveCaps(settings): Pair<Int, Int> {
    val budget = ContextBudget.totalBudget(contextChars, nPredict * 4)
    return ContextBudget.allocate(prefixChars, suffixChars, budget)
}

// 有跨文件上下文:跨文件优先
fun effectiveCapsWithCrossFile(settings): Triple<Int, Int, Int> {
    val budget = ContextBudget.totalBudget(contextChars, nPredict * 4)
    return ContextBudget.allocateWithCrossFile(crossFileMaxChars, prefixChars, suffixChars, budget)
}
```

### 测试

- `src/test/kotlin/com/llmidea/completion/completion/FimPromptBuilderTest.kt` — FIM 标记顺序、空上下文、prefix 取尾、suffix 取头、metadata 插入、crossFile 插入、长度边界、中文、CRLF、surrogate pair。

---

## 4. 上下文预算与截断

### ContextBudget

- `src/main/kotlin/com/llmidea/completion/completion/ContextBudget.kt`

纯函数，按字符（非 token）计算：

```
总预算 = contextChars - nPredict * 4  (4 字符/token 近似)
```

分配优先级:
1. 无跨文件: prefix 优先 → suffix 用余量
2. 有跨文件: crossFile 优先 → prefix 余量 → suffix 余量

### ContextTruncator

- `src/main/kotlin/com/llmidea/completion/completion/ContextTruncator.kt`

输入 `CharSequence` 视图（不复制整文档），保证:
- prefix 取尾部，对齐到行首（截断点后的第一个换行之后开始）
- suffix 取头部，对齐到行末（截断点前的最后一个换行之后结束）
- 不切断 surrogate pair（低位代理项回退）

### 测试

- `src/test/kotlin/com/llmidea/completion/completion/ContextBudgetTest.kt` — 预算分配、跨文件优先级、边界情况。

---

## 5. 跨文件上下文

- `src/main/kotlin/com/llmidea/completion/completion/CrossFileContextGatherer.kt`

### 三种模式

| 模式 | 行为 | 性能 |
|------|------|------|
| `NONE` | 不收集 | 无 |
| `IMPORTS` | 遍历 PSI 第一层子节点，识别 `import`/`package`/`#include`/`using` 等语句 | 极低（单文件 PSI 遍历） |
| `SYMBOLS` | 从光标向上查找 `PsiReference`（最多 5 层），resolve 到定义，提取定义所在文件的前 3 行签名 | 中（跨文件 PSI 解析） |

### 格式化

```
// imports:
import com.example.Foo
import com.example.Bar
```

```
// related symbols:
// from Foo.kt:
class Foo(val name: String)
// from Bar.kt:
fun process(foo: Foo): Result
```

### 约束

- 只查一层引用，不做递归
- 同文件定义不算跨文件
- 同名文件去重
- 总长度受 `crossFileMaxChars` 限制（从上下文预算优先扣除）

### 测试

- `src/test/kotlin/com/llmidea/completion/completion/CrossFileContextGathererTest.kt` — IMPORTS/SYMBOLS 模式、格式化、截断。

---

## 6. 结果清洗

- `src/main/kotlin/com/llmidea/completion/completion/CompletionSanitizer.kt`

纯函数，不依赖平台，处理步骤:

### 清洗流程

```
raw → 去特殊 token → 去围栏 → 删控制字符 → 规范换行 → 退化检测 → 截断行数/字符 → suffix 去重 → 换行符转换
```

### 各步骤详解

| 步骤 | 方法 | 说明 |
|------|------|------|
| 去特殊 token | `specialTokenRegex` | 匹配 `<\|...\|>` 模式，删除 FIM/IM/EOS 等标记 |
| 去围栏 | `fencedRegex` | 仅在整段被 `\`\`\`` 包裹时去除 |
| 删控制字符 | `stripControlChars` | 保留 `\t` `\n` `\r`，删除 0x00-0x08, 0x0B, 0x0C, 0x0E-0x1F, 0x7F |
| 规范换行 | `replace("\r\n", "\n")` | 统一为 `\n` 便于后续处理 |
| 退化检测 | `dedupeRepetition` | 检测模型陷入循环时的重复输出，有 3 层检测 |
| 截断 | `capLines` / `capChars` | 防止异常长响应 |
| suffix 去重 | `dedupeOverlap` | 计算补全尾部与光标后文本的最长安全重叠（上限 256 字符）并删除 |
| 换行符转换 | `replace("\n", lineSeparator)` | 转换为目标文档行分隔符 |

### 退化检测（3 层）

1. **行内字符级退化**: 单行长度 ≥ 80 且包含重复子串模式（如 `"PlayerPlayerEmailPlayerEmailMergePlayerEmailMergeRData..."`）
2. **逐行重复**: 同一行（trim 后）出现 ≥ 2 次则从该行截断
3. **行尾特征重复**: 多行的行尾特征（最后一个分号前的内容）重复 ≥ 3 次则截断

### 流式增量清洗

`incrementalClean()` / `incrementalDelta()` — 流式补全过程中对累积文本做轻量清洗:
- 不做 suffix 去重（suffix 在流式过程中可能还在变）
- 不做行数/字符上限
- 仍去特殊 token、控制字符、规范换行

### 测试

- `src/test/kotlin/com/llmidea/completion/completion/CompletionSanitizerTest.kt` — 特殊 token、围栏、控制字符、suffix 重叠、缩进保留、退化重复。
- `src/test/kotlin/com/llmidea/completion/completion/RepetitionSanitizerTest.kt` — 行内/逐行/行尾特征退化检测完整覆盖。

---

## 7. 流式补全

- `LlamaCompletionProvider.streamCompletion()` — 流式路径入口
- `LlamaClient.completeStreaming()` — llama.cpp SSE 流式实现
- `LlamaConnectionService.requestStreamingCompletion()` — 按 backend 路由

### 实现

**llama.cpp 流式**:
- `POST /completion` 带 `stream: true`
- 响应: SSE 格式 `data: {"content":"...","stop":false}\n\n`
- `HttpResponse.BodyHandlers.ofLines()` 逐行解析
- 每行以 `data:` 开头，JSON 解析为 `StreamingChunk`
- `stop=true` 或 `[DONE]` 标记结束

**协程取消**:
- `invokeOnCancellation` 关闭 body Stream 以解除阻塞读
- `ensureActive` 在行间做协作式取消检查

**DeepSeek API 回退**:
- 不支持流式，回退为非流式一次性请求，把结果包装为单个 `Token` + `Done` 事件

### 增量清洗

`InlineCompletionSuggestion.withFlow` 每次 emit 都会被顺序拼接:
- 每次 emit 只发相对已展示内容的增量文本
- `incrementalDelta()` 计算本次应追加的增量
- 若清洗结果不以已展示内容开头（需回删），返回 null 停止追加

### 流式状态

- 收到第一个 token → `recordSuccess()`
- 流正常结束无 token → 等价于 Empty，不计失败
- 错误事件 → 自动触发静默，手动触发弹通知

---

## 8. 连接状态机与熔断

- `src/main/kotlin/com/llmidea/completion/conn/ConnectionModels.kt`
- `src/main/kotlin/com/llmidea/completion/conn/ConnectionStateTransition.kt`
- `src/main/kotlin/com/llmidea/completion/conn/LlamaConnectionService.kt`

### 状态定义

```kotlin
enum class ConnectionState { UNKNOWN, CONNECTING, READY, OFFLINE, ERROR }
```

### 状态转换

| 事件 | 前一状态 | 新状态 |
|------|---------|--------|
| 探活开始 | 任意 | CONNECTING |
| 探活成功 | 任意 | READY |
| 探活失败（离线/超时） | 任意 | OFFLINE |
| 探活失败（HTTP 4xx/5xx/协议错） | 任意 | ERROR |
| 手动重试/配置变更 | 任意 | UNKNOWN → CONNECTING |
| 成功 | 任意 | READY |

### 熔断

- 连续失败计数 `consecutiveFailures`（AtomicInteger）
- 阈值: 3 次
- 指数退避: `2 * 2^(n-3)` 秒，封顶 60 秒
- 熔断期内自动触发直接返回 `Unavailable`，不真正发请求
- 解除熔断条件: 手动触发、配置变更、测试连接、手动重试、冷却到期

### 故障分类

```kotlin
enum class ErrorCategory { OFFLINE, TIMEOUT, HTTP_4XX, HTTP_429, HTTP_5XX, PROTOCOL_ERROR }
```

### 测试

- `src/test/kotlin/com/llmidea/completion/conn/ConnectionStatusTextTest.kt` — 状态文本格式化。

---

## 9. 状态栏 Widget

- `src/main/kotlin/com/llmidea/completion/conn/ConnectionStatusBarWidget.kt`
- `src/main/kotlin/com/llmidea/completion/conn/ConnectionStatusText.kt`

### 注册

通过 `plugin.xml` 的 `statusBarWidgetFactory` 扩展点注册:
```xml
<statusBarWidgetFactory id="LlmIdea.ConnectionWidget"
    implementation="com.llmidea.completion.conn.ConnectionStatusBarWidgetFactory"/>
```

### 显示

`ConnectionStatusText.describe(status)` 返回 (text, tooltip) 对:

| 状态 | 文本 | tooltip |
|------|------|---------|
| UNKNOWN | `LLM …` | LLM 补全:尚未检测服务器 |
| CONNECTING | `LLM ⟳` | LLM 补全:正在连接服务器 |
| READY | `LLM ✓` | LLM 补全:服务器就绪 |
| OFFLINE | `LLM ✗` | LLM 补全:无法连接服务器 — {reason} |
| ERROR | `LLM ⚠` | LLM 补全:{reason} |

### 点击菜单

点击弹出 Popup，提供:
- 启动大模型（执行启动脚本）
- 停止大模型（执行停止脚本）
- 重试连接（重置熔断 + 探活）
- 打开设置

### 订阅

`CoroutineScope.launch` 订阅 `LlamaConnectionService.status` StateFlow，`collectLatest` 更新 widget 文本。

---

## 10. 配置持久化与校验

### 持久化

- `src/main/kotlin/com/llmidea/completion/config/CompletionSettings.kt`

`@State` + `@Service(Level.APP)`，数据存到 `llm-idea-completion.xml`。

`loadState()` 后调用 `normalize()` 自动修复损坏值:
- NaN/Infinity temperature → 默认 0.2
- 负数 → 0 或默认
- 非法枚举值 → 默认
- prefix 和 suffix 同时为 0 → 恢复默认

### 设置页 UI

- `src/main/kotlin/com/llmidea/completion/config/CompletionConfigurable.kt`

`Configurable` 接口，注册到 `Tools` 父菜单下。手动同步:
- `createComponent()` — 从 settings 初始化 UI
- `isModified()` — 判断 UI 是否被修改
- `apply()` — 校验通过后写回 settings + 重置熔断 + 后台探活
- `reset()` — 从 settings 恢复 UI

### 校验器

- `src/main/kotlin/com/llmidea/completion/config/CompletionSettingsValidator.kt`

纯函数，输入 UI 文本字段，输出 `ValidatedSettings`。任一字段非法抛 `ConfigurationException`，指明具体字段和原因。

校验范围:
- URL: 非空、http(s) 绝对地址、含 host
- 数字: 解析为 int/double、范围检查
- 枚举: 必须是合法值
- DEEPSEEK_API 模式下 apiKey/apiBaseUrl/apiModel 必填
- 语言列表: 只含字母数字逗号空格

### 测试

- `src/test/kotlin/com/llmidea/completion/config/CompletionSettingsValidatorTest.kt` — URL/负数/NaN/Infinity/零上下文/超界/非法枚举/DEEPSEEK_API 必填校验。

---

## 11. API Key 安全存储

- `src/main/kotlin/com/llmidea/completion/config/ApiKeyStore.kt`

### 设计动机

API key 不走 `PersistentStateComponent`（会明文落盘到 XML），而是通过 `PasswordSafe`:
- Windows: Credential Manager
- macOS: Keychain
- Linux: 临时文件

### 接口

```kotlin
class ApiKeyStore {
    fun load(): String?       // 从 keystore 读取
    fun save(apiKey: String)  // 写入 keystore（空串 = 删除）
    fun clear()               // 从 keystore 删除
}
```

### 凭证属性

```kotlin
CredentialAttributes(SERVICE_NAME = "llm-idea-completion", ACCOUNT_NAME = "deepseek-api-key")
```

### 设置页集成

`CompletionConfigurable` 的 `create/isModified/apply/reset` 都同步 `apiKeyField`:
- `createComponent`: 从 `ApiKeyStore.load()` 读取
- `apply`: 调用 `ApiKeyStore.save(validated.apiKey)`
- `reset`: 从 `ApiKeyStore.load()` 恢复

---

## 12. 手动触发动作

- `src/main/kotlin/com/llmidea/completion/action/TriggerCompletionAction.kt`

### 关键决策

转发 `IdeActions.ACTION_CALL_INLINE_COMPLETION`（不是 `ACTION_INSERT_INLINE_COMPLETION`）。

`ACTION_INSERT_INLINE_COMPLETION` 只负责"接受并插入当前已有 inline suggestion"，不会创建 `DirectCall`。`ACTION_CALL_INLINE_COMPLETION` 才是真正发起一次 DirectCall 请求的动作。

### 实现

```kotlin
class TriggerCompletionAction : AnAction() {
    override fun actionPerformed(e: AnActionEvent) {
        val callInline = ActionManager.getInstance()
            .getAction(IdeActions.ACTION_CALL_INLINE_COMPLETION) ?: return
        ActionUtil.invokeAction(callInline, e.dataContext, "LlmIdea.TriggerCompletion", null, null)
    }
}
```

### 注册

`plugin.xml`:
```xml
<action id="LlmIdea.TriggerCompletion"
        class="com.llmidea.completion.action.TriggerCompletionAction"
        text="Trigger LLM Completion"
        description="Manually request an inline completion at the cursor">
    <keyboard-shortcut keymap="$default" first-keystroke="alt BACK_SLASH"/>
</action>
```

`id` 必须与 actionPerformed 的 source 字符串一致。修饰符必须小写(`alt`)，否则注册失败。

---

## 13. 启停脚本

`LlamaConnectionService.startModel()` / `stopModel()`:

- `src/main/kotlin/com/llmidea/completion/conn/LlamaConnectionService.kt:395-432`

### 执行策略

| 脚本类型 | 等待策略 | 说明 |
|---------|---------|------|
| 启动脚本 | 不等待 | 服务器进程长期运行，后台执行 |
| 停止脚本 | 等待退出（10s 超时） | 停止脚本应快速退出 |

### 执行方式（按扩展名）

| 扩展名 | 执行命令 | 平台 |
|--------|---------|------|
| `.bat` / `.cmd` | `cmd /c "chcp 65001 >nul & \"path\""` | Windows |
| `.ps1` | `powershell -ExecutionPolicy Bypass -File <path>` | Windows |
| `.sh` | `bash <path>` | Unix |

### Windows .bat 编码处理

`createAsciiTempBat()` — 解决 cmd.exe OEM 编码问题:
1. 读 UTF-8 原始 bat
2. 去除非 ASCII 字符（替换为空格）
3. LF → CRLF
4. 写入临时 US-ASCII 编码 .bat 文件
5. 执行临时文件

### 探活

启动脚本执行后等待 3 秒（给模型加载留时间），然后调用 `probe()` 探活。成功置 READY，失败置 OFFLINE。

---

## 14. 语言范围过滤

- `src/main/kotlin/com/llmidea/completion/completion/LanguageGate.kt`

### 实现

```kotlin
object LanguageGate {
    fun parseDisabledList(disabled: String): List<String> =
        disabled.split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }

    fun isDisabled(languageId: String, disabled: String): Boolean {
        val id = languageId.lowercase()
        return parseDisabledList(disabled).any { it == id }
    }
}
```

### 使用

`LlamaCompletionProvider.getSuggestionDebounced()` 中调用:
```kotlin
val langId = request.file?.language?.id
if (langId != null && LanguageGate.isDisabled(langId, settings.disabledLanguages)) {
    return InlineCompletionSuggestion.empty()
}
```

---

## 15. 失败通知

- `src/main/kotlin/com/llmidea/completion/completion/FailureNotifier.kt`

### 策略

| 触发方式 | 行为 |
|---------|------|
| 自动触发失败 | 静默，只更新状态栏状态 |
| 手动触发失败 | 弹一次气球通知（NotificationType.WARNING），说明原因 |

### 去重

相同原因 10 秒内不重复弹窗，避免连续按 `Alt+\` 导致通知刷屏。

```kotlin
private const val DEDUP_WINDOW_MS = 10_000L
```

### 通知组

`plugin.xml` 注册:
```xml
<notificationGroup id="LlmIdea" displayType="BALLOON"/>
```