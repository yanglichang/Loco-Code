# 仓库指南

## 构建与验证

- 使用仓库内置的 Gradle 8.10.2 wrapper（Windows 下为 `.\gradlew.bat`）；不要改用系统 Gradle。
- Gradle 必须运行在 JDK 17 上。本机系统 `java` 版本较旧，因此 `gradle.properties` 将 daemon 固定到 `D:/llm/jdk-17.0.2`。若该路径不存在，应通过 `org.gradle.java.home` 指向另一个 JDK 17，不能直接使用系统 JVM 构建。
- 快速源码检查：`.\gradlew.bat compileKotlin`。
- 完整自动检查：`.\gradlew.bat build`。该任务会编译、插桩并运行 `test`，但**不会**生成可安装的插件 ZIP。
- 打包命令：`.\gradlew.bat buildPlugin`；ZIP 输出到 `build/distributions/`。`buildPlugin` 不运行测试，需要经过测试的安装包时应依次运行 `build` 和 `buildPlugin`。
- 使用 `.\gradlew.bat runIde` 启动 IC 2023.3.8 沙盒。只有实际验证补全功能时才需要运行 llama.cpp server，编译和测试不依赖它。
- 当前没有 `src/test` 测试源码，也没有 lint 或格式化任务。添加测试后，可使用 `.\gradlew.bat test --tests "fully.qualified.TestClass.methodName"` 运行单个 JUnit Platform 测试。

## 架构

- 项目只有一个 Gradle 模块。运行时注册和真正的插件入口位于 `src/main/resources/META-INF/plugin.xml`，实现代码位于 `src/main/kotlin/com/llmidea/completion/`。
- 补全流程：`LlamaCompletionProvider` -> `LlamaConnectionService`（统一持有 client/状态/熔断）-> `LlamaClient`（`POST /completion`）-> `CompletionSanitizer` 清洗 -> 灰色文本元素。Provider 不再直接持有 `LlamaClient`。
- `LlamaClient.complete()` 是挂起函数，返回区分性 `LlamaResponse`（`Ok`/`Empty`/`HttpError`/`ProtocolError`/`ConnectError`），底层用 `HttpClient.sendAsync` + `suspendCancellableCoroutine`，协程取消时同步取消 Future。
- `LlamaConnectionService`（应用级服务，`com.llmidea.completion.conn`）维护 `ConnectionStatus` 状态机（`UNKNOWN`/`CONNECTING`/`READY`/`OFFLINE`/`ERROR`），连续失败 3 次起按指数退避熔断，配置变更/测试连接/手动重试时 `resetCircuit()`。状态由 `StateFlow` 暴露，`ConnectionStatusBarWidget` 订阅并渲染到状态栏。纯函数部分抽到 `ConnectionStateTransition`/`BackoffCalculator`/`ErrorClassifier`/`ConnectionStatusText`，便于单测。
- `CompletionSettings` 是应用级持久化服务，数据保存到 `llm-idea-completion.xml`。`loadState()` 后会 `normalize()` 规范化损坏旧值。`CompletionConfigurable` 在 `createComponent`、`isModified`、`apply`、`reset` 中手动同步 UI 字段，并额外有"测试连接"按钮；新增设置时必须同时更新这四处。
- `CompletionSettingsValidator`（`com.llmidea.completion.config`）对 URL/temperature/nPredict/debounce/prefix-suffix 做纯函数式校验，`apply()` 先全部校验通过再原子写回，非法输入抛 `ConfigurationException`。
- `modelAlias` 和 `modelVariant` 目前只用于 UI 和持久化，不会发送给 llama.cpp。实际请求参数是 `serverUrl`、`temperature` 和 `nPredict`；上下文限制和触发行为也直接读取同一个设置服务。
- 端到端检查使用 `<serverUrl>/health` 探活，并向 `<serverUrl>/completion` 请求补全；失败只记录限频日志（状态码/耗时/请求 id，不记补全文本或响应正文），通过状态栏与一次性的"手动触发失败"气球提示反馈给用户。

## 耦合约束

- `LlamaCompletionProvider.id` 必须与 `plugin.xml` 中的 `<inline.completion.provider id>` 完全一致。
- 手动操作转发到 IntelliJ 的 `ACTION_CALL_INLINE_COMPLETION`（不是 `ACTION_INSERT_INLINE_COMPLETION`，后者只接受已有建议、不会发起新 DirectCall）；Kotlin 和 `plugin.xml` 中的 `LlmIdea.TriggerCompletion` ID 必须同步。`plugin.xml` 的快捷键修饰符必须保持小写（`alt BACK_SLASH`），否则操作注册会失败。
- `LlamaConnectionService`、`notificationGroup id="LlmIdea"`、`statusBarWidgetFactory id="LlmIdea.ConnectionWidget"` 都在 `plugin.xml` 注册，改动需同步。
- 项目目标平台是 IntelliJ Community 2023.3.8（`sinceBuild=233`），Java/Kotlin 版本为 17。内联补全 API 与该平台版本紧密相关；升级平台后必须使用 `runIde` 验证，不能只检查编译结果。
- FIM 上下文限制按字符数计算，不是 token 数：前缀保留尾部，后缀保留头部。请求特意使用双换行停止（`stop=["\n\n"]`）；修改它会改变插件的单行/单块补全行为。
