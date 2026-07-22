# LLM Idea Completion

A JetBrains IDE inline code completion plugin powered by local llama.cpp inference or DeepSeek API.
Displays gray ghost text at the editor cursor, supporting multiple backends, streaming output, cross-file context, and connection status feedback.

## Backend Support

| Backend | Mode | Request Endpoint | Health Check |
|---------|------|-----------------|--------------|
| **LLAMA_CPP** (local) | Qwen FIM prompt | `POST /completion` | `GET /health` |
| **DEEPSEEK_API** (cloud) | prefix/suffix direct | `POST /beta/completions` | `GET /models` |

## Quick Start

1. Build: `.\gradlew.bat build`
2. Run sandbox: `.\gradlew.bat runIde`
3. Configure backend in Settings → Tools → LLM Idea Completion
4. Start typing — ghost text appears after 300ms debounce
5. `Tab` to accept, `Esc` to dismiss, `Alt+\` to manually trigger

## Build

```bash
.\gradlew.bat build         # compile + test
.\gradlew.bat runIde        # launch sandbox IDE
.\gradlew.bat buildPlugin   # package ZIP to build/distributions/
```

Requirements: JDK 17, Gradle 8.10.2 (wrapper included), IntelliJ Platform 2023.3+.

## Key Features

- **Dual backend**: Local llama.cpp or cloud DeepSeek API
- **Cancellable HTTP**: `sendAsync` + `suspendCancellableCoroutine`, old requests cancel immediately
- **Result sanitization**: Removes special tokens, code fences, control chars, suffix duplicates
- **Configuration validation**: Full field validation, auto-normalization of corrupted state
- **Circuit breaker**: 3 consecutive failures → exponential backoff (2s → 60s)
- **Status bar**: Connection state indicator with click-to-retry
- **Cross-file context**: IMPORTS / SYMBOLS modes for richer completions
- **Streaming**: SSE-based progressive ghost text rendering
- **Secure API key**: Stored via IntelliJ PasswordSafe, never in XML

## Settings

Tools → LLM Idea Completion:

| Field | Default | Description |
|-------|---------|-------------|
| Backend | `LLAMA_CPP` | LLAMA_CPP / DEEPSEEK_API |
| Server URL | `http://127.0.0.1:8080` | llama.cpp server address |
| API Key | (empty) | DeepSeek API Key (system keystore) |
| API Base URL | `https://api.deepseek.com` | DeepSeek API base URL |
| API Model | `deepseek-v4-flash` | DeepSeek model name |
| Temperature | `0.2` | Sampling temperature |
| n_predict | `128` | Max generated tokens |
| Debounce (ms) | `300` | Auto-trigger debounce |
| Completion mode | `MULTI_LINE` | SINGLE_LINE / MULTI_LINE |
| Cross-file context | `NONE` | NONE / IMPORTS / SYMBOLS |

## Project Structure

```
src/main/kotlin/com/llmidea/completion/
├── action/TriggerCompletionAction.kt
├── completion/
│   ├── LlamaCompletionProvider.kt
│   ├── LlamaClient.kt
│   ├── OpenAiFimClient.kt
│   ├── FimPromptBuilder.kt
│   ├── CompletionSanitizer.kt
│   ├── ContextBudget.kt
│   ├── ContextTruncator.kt
│   ├── CrossFileContextGatherer.kt
│   ├── LanguageGate.kt
│   └── FailureNotifier.kt
├── config/
│   ├── CompletionSettings.kt
│   ├── CompletionConfigurable.kt
│   ├── CompletionSettingsValidator.kt
│   └── ApiKeyStore.kt
└── conn/
    ├── LlamaConnectionService.kt
    ├── ConnectionModels.kt
    ├── ConnectionStateTransition.kt
    ├── ConnectionStatusBarWidget.kt
    └── ConnectionStatusText.kt
```