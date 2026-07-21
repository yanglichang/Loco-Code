# LLM Idea Completion

本地 llama.cpp server 驱动的 JetBrains IDE inline 代码补全插件。
在编辑器光标处给出灰色 ghost text,基于本地运行的 Qwen2.5-Coder-7B + 0.5B 投机解码,无需联网、无需 API key。

## 架构

```
JetBrains IDE (ghost text)
        │  InlineCompletionProvider
        ▼
LlamaCompletionProvider  ── 防抖 + 取消(DebouncedInlineCompletionProvider)
        │
        ▼
FimPromptBuilder  ── 拼 Qwen FIM prompt:<|fim_prefix|>…<|fim_suffix|>…<|fim_middle|>
        │
        ▼
LlamaClient  ── HTTP POST /completion
        │
        ▼
本地 llama.cpp server (127.0.0.1:8080)
   主:Qwen2.5-Coder-7B Base Q4_K_M
   草稿:qwen2.5-coder-0.5b Q8_0 (投机解码)
```

## 模型选型

| 模型 | 用途 | 备注 |
|---|---|---|
| **Qwen2.5-Coder-7B Base** (Q4_K_M, ~4.4GB) | 默认 | 原生 FIM 训练,inline 补全主场,输出干净停在光标处 |
| Qwen2.5-Coder-7B-Instruct | 备选 | FIM token 可用但 SFT 倾向多写注释/解释 |

实测 Base 在 `def fibonacci` 补全任务上 27 token 自然 EOS 停止,精准输出 `fibonacci(n-1) + fibonacci(n-2)`,无越界、无解释。

投机解码配置(0.5B 草稿 + 7B 主):**88% 接受率,~103 tok/s**。

## 环境要求

- JDK 17+(用 Gradle 构建,IntelliJ Platform Gradle Plugin 2.x 要求)
- Gradle 8.7+(项目自带 wrapper)
- IntelliJ Platform 2023.3+(InlineCompletionProvider API 自 2023.2 稳定,2023.3 更完整)
- 本地 llama.cpp server(已配置好)

## 构建

```bash
# 项目根目录
./gradlew build         # 编译 + 打包
./gradlew runIde        # 启动沙盒 IDE 实例验证(不影响日常 IDE 配置)
```

构建产物:`build/distributions/idea-completion-plugin-0.1.0.zip`(可装到任意 JetBrains IDE)。

## 启动本地 server

```bash
# D:\llm\start-server-fast.bat 已配置为 Base + 0.5B 投机解码
# 双击运行,或命令行:
cd D:\llm\llama-b9049-bin-win-cuda-12.4-x64
./llama-server.exe \
  -m D:/llm/models/Qwen2.5-Coder-7B.Q4_K_M.gguf \
  -md D:/llm/models/qwen2.5-coder-0.5b-q8_0.gguf \
  -ngl 99 -ngld 99 -c 8192 -np 1 -fa on \
  --spec-draft-n-max 32 --spec-draft-p-min 0.75 \
  --alias qwen-7b-coder --port 8080 --host 127.0.0.1
```

验证 server 在线:
```bash
curl http://127.0.0.1:8080/health   # {"status":"ok"}
```

## 使用

1. 启动本地 llama-server(见上)
2. 装插件(`runIde` 沙盒 / 打包 zip 装到日常 IDE)
3. 打开任意代码文件,正常打字
4. 停顿 300ms 后光标处自动出现灰色 ghost text
5. **Tab** 接受 / **Esc** 取消 / **Alt+\\** 手动触发

## 配置

Settings → Tools → LLM Idea Completion:

| 配置项 | 默认值 | 说明 |
|---|---|---|
| Server URL | `http://127.0.0.1:8080` | llama.cpp server 地址 |
| Model alias | `qwen-7b-coder` | 仅显示用 |
| Model variant | `base` | base / instruct |
| Temperature | `0.0` | inline 补全建议贪心 |
| n_predict | `64` | 单次最大生成 token |
| Debounce (ms) | `300` | 自动触发防抖 |
| Auto trigger | `true` | 打字自动触发 |
| Prefix chars | `6000` | 光标前 context 截断(近似 token,4 字符/token) |
| Suffix chars | `2000` | 光标后 context 截断 |

配置改完即时生效,无需重启 IDE。

## FIM 请求格式

对齐 llama.cpp `/completion` 端点 + Qwen2.5-Coder FIM 模板:

```json
{
  "prompt": "<|fim_prefix|>{光标前}<|fim_suffix|>{光标后}<|fim_middle|>",
  "n_predict": 64,
  "temperature": 0,
  "samplers": ["top_k"],
  "top_k": 1,
  "stream": false,
  "stop": ["\n\n"]
}
```

非流式:一次请求等完整返回,ghost text 一次到位。后续可升级为流式逐字浮现。

## 防抖与取消机制

`LlamaCompletionProvider` 继承 `DebouncedInlineCompletionProvider`(2023.3 API):
- **防抖**:打字事件经 `getDebounceDelay` 配置的毫秒数(默认 300ms)延时后才真正发请求
- **取消在途请求**:用户继续打字时,父类自动取消上次未完成的 suspend coroutine,避免旧请求覆盖新光标位置
- **手动触发跳过防抖**:`Alt+\` 触发 `InlineCompletionEvent.DirectCall`,立即发请求

## 项目结构

```
src/main/
├── kotlin/com/llmidea/completion/
│   ├── LlmIdeaPlugin.kt                 # ApplicationService 入口
│   ├── config/
│   │   ├── CompletionSettings.kt        # @State 持久化配置
│   │   └── CompletionConfigurable.kt    # Settings UI
│   ├── completion/
│   │   ├── LlamaCompletionProvider.kt   # DebouncedInlineCompletionProvider
│   │   ├── LlamaClient.kt               # HTTP /completion + 探活
│   │   └── FimPromptBuilder.kt          # Qwen FIM prompt 拼装
│   └── action/
│       └── TriggerCompletionAction.kt   # Alt+\ 手动触发
└── resources/META-INF/plugin.xml
```

## 验证记录

- ✅ `./gradlew compileKotlin` 通过(2023.3 API 全部正确)
- ✅ `./gradlew runIde` 沙盒 IDE 启动,插件加载无 `Plugin to blame` 报错
- ✅ Base 模型 FIM 输出干净(27 token 自然 EOS,无越界)
- ✅ 投机解码 88% 接受率,103 tok/s
- ✅ 端到端:沙盒 IDE 打字 → plugin 自动触发 → server 收到 POST /completion 200 → ghost text 显示

## 已知限制

- 单行/单块补全:`stop=["\n\n"]` 在双换行处停,适合补单行表达式或单个函数体片段;不适合补整段多行函数(可改 `stop` 调整)
- 非流式:ghost text 一次出现,没有逐字浮现动效
- 无状态指示:右下角没有连接状态 icon(plan 中第 7 项的 StatusWidget 未实现)
- 跨 IDE 兼容:目标 2023.3+,更低版本(2023.1/2023.2)无 inline completion API
