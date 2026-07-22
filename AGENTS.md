# 仓库指南

## 构建与验证

- 使用仓库内置的 Gradle 8.10.2 wrapper（Windows 下为 `.\gradlew.bat`）；不要改用系统 Gradle。
- Gradle 必须运行在 JDK 17 上。本机系统 `java` 版本较旧，因此 `gradle.properties` 将 daemon 固定到 `D:/llm/jdk-17.0.2`。若该路径不存在，应通过 `org.gradle.java.home` 指向另一个 JDK 17，不能直接使用系统 JVM 构建。IDE 运行时由 IntelliJ Platform Gradle Plugin 自动下 JBR，不受此设置影响。
- 快速源码检查：`.\gradlew.bat compileKotlin`。
- 完整自动检查：`.\gradlew.bat build`。该任务会编译、插桩并运行 `test`，但**不会**生成可安装的插件 ZIP。
- 打包命令：`.\gradlew.bat buildPlugin`；ZIP 输出到 `build/distributions/`。`buildPlugin` 不运行测试，需要经过测试的安装包时应依次运行 `build` 和 `buildPlugin`。
- 使用 `.\gradlew.bat runIde` 启动 IC 2023.3.8 沙盒。只有实际验证补全功能时才需要运行 llama.cpp server，编译和测试不依赖它。
- 测试在 `src/test/kotlin/...`，JUnit Platform（`kotlin-test` + `junit-jupiter`）。跑单测：`.\gradlew.bat test --tests "com.llmidea.completion.completion.LlamaClientHttpTest"`（类全名，可再带 `.方法名`）。`LlamaClientHttpTest` 用 JDK 内置 `com.sun.net.httpserver.HttpServer` 做桩，不依赖平台、不依赖真实 llama.cpp。注意：`build.gradle.kts` 显式依赖 `junit:junit:4.13.2`，因为 IntelliJ Platform 的 JUnit5 测试框架注册了依赖 JUnit 3 兼容类（`junit.framework.TestCase`）的监听器，去掉会启动失败。
- 没有独立的 lint / 格式化 / typecheck 任务；`compileKotlin` 即类型检查。

## 架构

- 项目只有一个 Gradle 模块。运行时注册和真正的插件入口位于 `src/main/resources/META-INF/plugin.xml`，实现代码位于 `src/main/kotlin/com/llmidea/completion/`。
- 补全流程：`LlamaCompletionProvider`（继承 `DebouncedInlineCompletionProvider`，打字走防抖、手动 DirectCall 跳过防抖）-> 构造 FIM prompt -> `LlamaConnectionService`（统一持有 client/状态/熔断/协程 scope）-> `LlamaClient`（`POST /completion`）-> `CompletionSanitizer` 清洗 -> 灰色文本元素。Provider 不直接持有 `LlamaClient`。
- 上下文管线（`completion/` 包）：`FimPromptBuilder` 用 Qwen FIM 格式（`<|fim_prefix|>...<|fim_suffix|>...<|fim_middle|>`）拼 prompt；截断交给 `ContextTruncator`（保证行边界与 code point 完整），预算分配在 `ContextBudget`；`CrossFileContextGatherer`（IMPORTS/SYMBOLS 模式）在 PSI 读锁内收集跨文件上下文；`LanguageGate` 按语言 ID 过滤。Provider 只取光标附近 `charsSequence.subSequence` 视图，不在大文件上整文档拷贝。FIM 上下文限制按**字符数**（非 token）计算：前缀保留尾部、后缀保留头部，nPredict 预留按 4 字符/token 近似扣除。
- `LlamaClient.complete()` 是挂起函数，返回区分性 `LlamaResponse`（`Ok`/`Empty`/`HttpError`/`ProtocolError`/`ConnectError`），底层用 `HttpClient.sendAsync` + `suspendCancellableCoroutine`，协程取消时同步取消 Future。`completeStreaming()` 返回 `Flow<StreamingEvent>`（`Token`/`Done`/错误事件），用 `BodyHandlers.ofLines()` 逐行解析 SSE；阻塞读的 Stream 不能被协程直接唤醒，需 `invokeOnCancellation` 关闭并在行间 `ensureActive` 协作式取消。
- `LlamaConnectionService`（应用级服务，`com.llmidea.completion.conn`）维护 `ConnectionStatus` 状态机（`UNKNOWN`/`CONNECTING`/`READY`/`OFFLINE`/`ERROR`），连续失败 3 次起按指数退避熔断，配置变更/测试连接/手动重试时 `resetCircuit()`。状态由 `StateFlow` 暴露，`ConnectionStatusBarWidget` 订阅并渲染到状态栏。纯函数部分抽到 `ConnectionStateTransition`/`BackoffCalculator`/`ErrorClassifier`/`ConnectionStatusText`，便于单测。该服务还含 `startModel()`/`stopModel()`：执行用户配置的启停脚本（.bat/.cmd/.ps1/.sh），启动脚本后台运行不等待、停止脚本等待退出（带 10s 超时）；Windows `.bat` 会先经 `createAsciiTempBat` 去非 ASCII + 转 CRLF 再执行，绕开 cmd.exe 的 OEM 编码问题。
- `CompletionSettings` 是应用级持久化服务，数据保存到 `llm-idea-completion.xml`。`loadState()` 后会 `normalize()` 规范化损坏旧值（NaN/超界回落默认）。字段较多（serverUrl/temperature/nPredict/debounceMs/autoTrigger/enabled/prefixChars/suffixChars/contextChars/maxFileChars/disabledLanguages/completionMode/maxNewLines/includeMetadata/cachePrompt/streaming/crossFileContext/crossFileMaxChars/startScriptPath/stopScriptPath/modelAlias/modelVariant/backend/apiBaseUrl/apiModel）。`CompletionConfigurable` 在 `createComponent`、`isModified`、`apply`、`reset` 中手动同步 UI 字段，并额外有"测试连接"按钮；新增设置时必须同时更新这四处及 `CompletionSettingsValidator.validate()`。**注意:** `apiKey` 不走 `PersistentStateComponent`（会明文落盘），而是通过 `ApiKeyStore`（应用级 service，走 `PasswordSafe` → 系统 keystore）存取；`CompletionConfigurable` 的 `create/isModified/apply/reset` 也需同步 apiKeyField。
- `CompletionSettingsValidator`（`com.llmidea.completion.config`）对所有数值字段做纯函数式校验，`apply()` 先全部校验通过再原子写回，非法输入抛 `ConfigurationException`。启停脚本路径只 trim、不做存在性校验。
- `modelAlias` 和 `modelVariant` 目前只用于 UI 和持久化，不会发送给 llama.cpp 或 DeepSeek API。实际请求参数是 `serverUrl`、`temperature`、`nPredict`、`stopTokens`、`cachePrompt`；上下文限制和触发行为也直接读取同一个设置服务。llama.cpp 请求用 `samplers=["top_k","top_p","temperature"]`、`top_k=40`、`top_p=0.9`；DeepSeek API 请求带 `Authorization: Bearer {apiKey}` header。
- 第五阶段引入 `backend` 字段（`LLAMA_CPP` / `DEEPSEEK_API`）。`LlamaConnectionService` 持有 `LlamaClient`（本地 llama.cpp）和 `OpenAiFimClient`（DeepSeek FIM API），按 backend 路由。`FimRequestData` 封装 prefix/suffix/metadata/crossFile/params，由 `LlamaCompletionProvider` 构造后交给 service；service 在 `LLAMA_CPP` 模式下用 `FimPromptBuilder` 拼 Qwen FIM prompt，在 `DEEPSEEK_API` 模式下把 metadata/crossFile prepend 到 prefix 后直发 `/beta/completions`。`probe()` 也按 backend 路由：llama.cpp 走 `/health`，DeepSeek 走 `/models`。`ApiKeyStore` 作为应用级 service 在 `plugin.xml` 注册。
- `completionMode` 决定 stop tokens：`SINGLE_LINE` -> `["\n"]`（只补当前行），`MULTI_LINE`（默认）-> `[]` 空列表（不设文本 stop，依赖 FIM 自然回环 + maxNewLines 兜底）。
- 端到端检查使用 `<serverUrl>/health` 探活，并向 `<serverUrl>/completion` 请求补全；失败只记录限频日志（状态码/耗时/请求 id，不记补全文本或响应正文），通过状态栏与一次性的"手动触发失败"气球提示反馈给用户。自动触发失败只更新状态、不弹通知；手动触发（DirectCall）失败才提示。

## 耦合约束

- `LlamaCompletionProvider.id` 必须与 `plugin.xml` 中的 `<inline.completion.provider id>` 完全一致（当前都是全限定类名）。
- 手动操作转发到 IntelliJ 的 `ACTION_CALL_INLINE_COMPLETION`（不是 `ACTION_INSERT_INLINE_COMPLETION`，后者只接受已有建议、不会发起新 DirectCall）；Kotlin 和 `plugin.xml` 中的 `LlmIdea.TriggerCompletion` ID 必须同步。`plugin.xml` 的快捷键修饰符必须保持小写（`alt BACK_SLASH`），否则操作注册会失败。
- `LlamaConnectionService`、`ApiKeyStore`、`notificationGroup id="LlmIdea"`、`statusBarWidgetFactory id="LlmIdea.ConnectionWidget"` 都在 `plugin.xml` 注册，改动需同步。
- 项目目标平台是 IntelliJ Community 2023.3.8（`sinceBuild=233`，`untilBuild` 不封顶），Java/Kotlin 版本为 17。内联补全（`InlineCompletionSuggestion.withFlow`）与该平台版本紧密相关；升级平台后必须用 `runIde` 验证，不能只检查编译结果。
