# 补全功能改进路线图

## 目标

当前插件已经打通自动触发、防抖、Qwen FIM、llama.cpp 请求和 ghost text 展示，但核心链路仍缺少可靠取消、配置校验、结果清洗、状态反馈和自动测试。本路线图优先解决会造成“手动触发无效、旧请求拖慢新请求、错误无感知、异常结果污染代码”的问题，再考虑流式、多行和跨文件上下文等增强功能。

## 当前能力

- `LlamaCompletionProvider` 接收文档变更事件并通过平台防抖后请求补全。
- `FimPromptBuilder` 按 Qwen FIM 格式拼接光标前后文本。
- `LlamaClient` 非流式调用 llama.cpp `POST /completion`。
- 补全结果作为单个灰色文本元素展示。
- 设置以应用级状态持久化，支持 Server URL、生成参数、触发开关和上下文字符数。
- 支持 `Tab` 接受、`Esc` 取消，并注册了 `Alt+\` 手动操作。

## 第一阶段：修复核心链路

### 1. 修复手动触发

**现状**

`TriggerCompletionAction` 转发的是 `IdeActions.ACTION_INSERT_INLINE_COMPLETION`。在目标平台 IC 2023.3.8 中，该动作负责接受并插入当前已有的 inline suggestion，不会请求新建议。真正创建 `InlineCompletionEvent.DirectCall` 的动作是 `IdeActions.ACTION_CALL_INLINE_COMPLETION`。

**影响**

- 没有 ghost text 时，`Alt+\` 通常没有效果。
- 已有 ghost text 时，`Alt+\` 会接受旧建议，而不是刷新建议。
- 关闭自动触发后，没有可靠的手动补全入口。

**改进**

- 将 `TriggerCompletionAction.kt` 转发的动作改为 `ACTION_CALL_INLINE_COMPLETION`。
- `update()` 同步检查目标动作、Editor 和 caret 是否可用。
- 增加 IC 2023.3.8 集成测试，验证 `Alt+\` 产生 `DirectCall` 而不是插入现有建议。

**验收标准**

- 关闭 `autoTrigger` 后，`Alt+\` 仍能请求新建议。
- 已显示建议时按 `Alt+\` 不会误接受旧建议。
- 无可用 Editor 时操作处于禁用状态。

### 2. 让 HTTP 请求真正可取消

**现状**

平台可以取消旧补全协程，但 `LlamaClient` 使用阻塞式 `HttpClient.send()`。`withContext(Dispatchers.IO)` 只会切换线程，不能中止正在执行的 HTTP 请求。旧请求可能持续到响应返回或 30 秒超时，并继续占用 llama.cpp 推理槽位。

**改进**

- 将 `LlamaClient.complete()` 改为挂起函数并使用 `HttpClient.sendAsync()`。
- 用可取消的协程桥等待 `CompletableFuture`，协程取消时同步取消 Future。
- 不要捕获并转换 `CancellationException`。
- 请求开始时记录文档 modification stamp，响应返回后只允许仍对应当前文档版本的结果展示。
- 将交互式补全超时调整为更短且可配置的 deadline。

**验收标准**

- 慢请求 A 发出后继续输入触发请求 B，A 能迅速取消。
- B 不会等待 A 的 30 秒超时。
- A 的晚到响应不能覆盖或展示在新文档状态上。
- 连续输入不会累积大量失去消费者的推理请求。

### 3. 增加补全结果清洗

**现状**

llama.cpp 返回的 `content` 只做空白判断，随后原样展示和插入。服务端的 `stop=["\n\n"]` 不能防止特殊 token、代码围栏、重复 suffix 或控制字符进入文档。

**改进**

增加纯函数式 `CompletionSanitizer`：

- 截断 `<|fim_prefix|>`、`<|fim_suffix|>`、`<|fim_middle|>` 和已知 EOS 标记。
- 仅在完整包裹响应时去除 Markdown 代码围栏。
- 删除 NUL 和不适合文档的控制字符。
- 保留有意义的前导缩进，不能直接对结果全局 `trim()`。
- 计算结果尾部与现有 suffix 头部的最长安全重叠并去重。
- 按当前文档格式规范化换行。
- 设置客户端最大字符数和最大行数，防止异常长响应。

**验收标准**

- 模型特殊标记和代码围栏不会显示或插入。
- 补全结果与现有右侧代码重叠时不会生成重复括号、标识符或代码行。
- Python、Kotlin 等依赖缩进的补全不会因清洗丢失前导空格。
- NUL 等控制字符不能进入文档。

### 4. 增加配置校验

**现状**

`CompletionConfigurable.apply()` 对无法解析的数字静默使用默认值，对可解析但非法的值没有限制。负上下文长度会导致 `substring` 异常，`NaN` 或 `Infinity` 可能导致 Gson 序列化失败，非法 URL 最终只表现为空建议。

**改进**

- 使用 `ConfigurationException` 或 IntelliJ 表单验证器拒绝非法输入。
- Server URL 必须是非空的绝对 `http` 或 `https` URI，并包含合法 host。
- temperature 必须是有限数值并处于明确范围内。
- `nPredict >= 1`，并设置合理上限。
- `debounceMs >= 0`，并避免极端长延迟。
- `prefixChars` 和 `suffixChars` 必须非负，且不能同时为零。
- `loadState()` 后统一规范化旧版本或外部损坏的配置。
- 将请求 DTO 创建和 `gson.toJson()` 纳入受控异常边界。

**验收标准**

- 非法配置无法应用，原有效配置不会被静默覆盖。
- 设置页明确指出具体错误字段和原因。
- 持久化文件中的非法旧值不会导致每次补全抛出异常。
- Apply 后 UI、内存设置和持久化状态保持一致。

### 5. 补齐核心自动测试

当前没有 `src/test` 测试源码。第一阶段至少覆盖：

- FIM 标记顺序、空上下文、prefix 取尾、suffix 取头和长度边界。
- 中文、CRLF、surrogate pair 和特殊 FIM 标记。
- 结果清洗中的缩进、代码围栏、控制字符和 suffix 重叠。
- HTTP 200、空响应、损坏 JSON、400、429、500、超时、断连和取消。
- URL、负数、`NaN`、`Infinity`、零上下文和超大值校验。
- Provider ID 与 `plugin.xml` ID 一致。
- 手动动作调用 `ACTION_CALL_INLINE_COMPLETION`。
- `autoTrigger=false` 时自动请求关闭，但手动请求仍可用。
- 新请求取消慢请求，旧结果不能晚到展示。

## 第二阶段：状态与可诊断性

### 1. 连接状态

现有 `LlamaClient.ping()` 没有调用者。应增加应用级连接状态：

- `connecting`：正在探活或首次请求。
- `ready`：服务器可用。
- `offline`：无法连接或超时。
- `error`：协议错误、配置错误或服务返回错误。

建议由应用服务统一持有 `LlamaClient`、连接状态和协程生命周期，避免 Provider 各自管理客户端。当前空的 `LlmIdeaPlugin` 可以承担该职责，或者删除空服务后新建职责明确的服务。

### 2. 测试连接与状态栏

- 设置页增加异步“测试连接”按钮，不能阻塞 EDT。
- 状态栏显示当前连接状态，并支持点击打开设置或重试。
- 手动触发失败时显示一次可操作提示。
- 自动触发失败只更新状态并记录限频日志，不能每次输入都弹通知。

### 3. 失败退避

- 连续连接失败后进行短期熔断或指数退避。
- 配置改变、点击测试连接或手动重试时解除熔断。
- 区分取消、超时、离线、HTTP 4xx、429、5xx 和响应协议错误。
- 日志记录状态码、耗时和请求 ID，默认不要记录补全文本或服务器响应正文，避免泄露代码内容。

**验收标准**

- 用户可以区分“模型返回空结果”和“服务器不可用”。
- 服务器离线时不会在每次文档变化后持续发起连接。
- 自动失败不骚扰用户，手动失败可以得到明确原因和修复入口。

## 第三阶段：补全质量与性能

### 1. 只提取光标附近上下文

当前 Provider 先复制完整文档的 prefix 和 suffix，再由 `FimPromptBuilder` 截断。大文件会创建多个接近完整文档大小的临时字符串。

- 根据 `prefixChars` 和 `suffixChars` 直接读取光标附近的 TextRange。
- 在同一文档快照内提取 prefix 和 suffix。
- 不要在网络调用期间持有 Read Action。
- 响应交付前检查 document modification stamp。

### 2. 明确上下文预算

当前限制按 UTF-16 字符单元计算，不是真实 token 数，也没有保证：

```text
prompt tokens + nPredict <= llama.cpp n_ctx
```

建议按顺序改进：

1. UI 明确使用 chars，而不是近似 token。
2. 截断时保证 code point、CRLF 和尽可能完整的行边界。
3. 增加模型上下文大小设置并预留 `nPredict` 预算。
4. 后续评估 llama.cpp tokenize 接口或兼容 tokenizer，提供更准确的 token 预算。

### 3. 文件与语言范围

- 增加插件总开关，与现有 `autoTrigger` 分离。
- 支持语言或文件类型白名单/黑名单。
- 跳过超大文件、非代码编辑器、Power Save Mode 和连接熔断状态。
- 明确与 JetBrains AI Assistant 等其他 inline completion Provider 的共存策略。

### 4. 修正无效或误导性设置

- `modelAlias` 和 `modelVariant` 当前只保存和显示，不参与请求或 prompt。
- 请求固定 `samplers=["top_k"]`、`top_k=1`，temperature 基本不能产生预期的采样变化。

短期建议移除这些无效控件或明确标注为说明信息。若要支持多模型，应引入模型 Profile，将以下参数成组管理：

- FIM 标记格式。
- stop 策略。
- sampler 参数。
- 上下文大小。
- 结果清洗规则。

## 第四阶段：可选增强

以下功能不应早于核心可靠性修复：

### 多行补全

- 增加“单行/多行”模式。
- 不再把 `stop=["\n\n"]` 作为唯一停止策略。
- 根据模型 Profile 和场景选择 stop、最大行数与最大 token 数。

### 流式补全

- 使用 llama.cpp streaming 降低首字等待时间。
- 将增量响应转换为 `InlineCompletionSuggestion.withFlow` 输出。
- 流式实现必须支持取消、UTF-8 分片、增量特殊 token 检测和最终 suffix 去重。

### 语言元数据与空文件补全

- 在严格预算内加入文件名、扩展名和 IntelliJ Language ID。
- 手动触发时允许空文件根据语言信息生成起始代码。
- 自动触发仍应避免在空白文档上频繁请求。

### Prompt Cache

- 评估 llama.cpp `cache_prompt` 等能力，减少连续相似请求的延迟。
- 缓存必须按文档和 prompt 内容隔离，不能错误复用其他文件上下文。

### 跨文件上下文

- 只选取当前文件相关符号或少量高相关片段。
- 设置严格 token 预算和文件范围。
- 提供关闭开关，并对非本地 Server URL 明确提示代码发送范围。
- 不应默认将整个项目内容发送给模型。

## 推荐实施顺序

1. 修复 `Alt+\` 手动动作。
2. 将 HTTP 改为真正可取消的异步调用。
3. 优化上下文快照并阻止旧响应展示。
4. 增加补全结果清洗器。
5. 增加配置校验和旧状态规范化。
6. 补齐第一阶段自动测试。
7. 增加测试连接、状态栏和失败退避。
8. 优化上下文预算、文件范围和设置真实性。
9. 最后评估多行、流式、Prompt Cache 和跨文件上下文。

## 第一阶段完成定义

满足以下条件后，核心补全链路才可视为稳定：

- 关闭自动触发后，`Alt+\` 可以可靠请求新建议。
- 新输入会立即取消旧请求，不会被旧推理拖延。
- 旧文档版本的响应不会显示。
- 非法设置无法应用，也不会因损坏持久化状态导致补全异常。
- 特殊 token、代码围栏、控制字符和重复 suffix 不会污染文档。
- 服务器离线和模型空结果可以被区分。
- 核心 FIM、清洗、HTTP、配置和手动触发行为都有自动测试。
