# LLM Idea Completion

A JetBrains IDE inline code completion plugin powered by local llama.cpp inference or DeepSeek API.
Displays gray ghost text at the editor cursor, supporting multiple backends, streaming output, cross-file context, AST code graph, and incremental RAG indexing.

## Architecture

```
JetBrains IDE (ghost text)
        │  InlineCompletionProvider (DebouncedInlineCompletionProvider)
        ▼
LlamaCompletionProvider  ── debounce + cancel + document version check
        │
        ▼
LlamaConnectionService  ── state machine / circuit breaker / backend routing
        │
        ├── LLAMA_CPP:
        │   FimPromptBuilder  ── Qwen FIM prompt (prefix/suffix/middle)
        │   ContextTruncator  ── line-boundary + code-point-aware truncation
        │   ContextBudget     ── prefix/suffix/crossFile/nPredict budget allocation
        │   CrossFileContextGatherer  ── IMPORTS / SYMBOLS modes
        │   LlamaClient       ── POST /completion (cancellable, optional SSE streaming)
        │
        └── DEEPSEEK_API:
            OpenAiFimClient   ── POST /beta/completions (Authorization: Bearer)
        │
        ▼
CompletionSanitizer  ── strip special tokens / control chars / fences / suffix dedup / line cap
        │
        ▼
InlineCompletionSuggestion.withFlow  ── progressive or one-shot ghost text
```

### Context Pipeline

```
File PSI tree
    │
    ├── RAG ── InMemoryVectorIndex (memory) ← EmbeddingStore (SQLite)
    │           EmbeddingClient → CodeIndexer (incremental)
    │           (in-memory vector search, SQLite persistence & warm-up, background incremental indexing)
    │
    ├── AST CodeGraph ── TreeSitterParser → AstExtractor → GraphBuilder
    │                     (AST parsing, symbol table, call/inheritance edges)
    │
    ├── CrossFileContextGatherer ── IMPORTS / SYMBOLS modes
    │
    ├── ContextTruncator ── truncate by budget, preserve line boundaries
    │
    └── ApiContextBuilder ── merge all contexts → final prompt
```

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

## Startup Configuration

### System Requirements

The plugin requires `llama-server` (from [llama.cpp](https://github.com/ggml-org/llama.cpp)) for code completion and RAG embedding. It searches in this order:

1. Start script directory
2. `cd` working directory in `.bat`/`.cmd` scripts
3. System PATH

### Two Startup Paths

**Path 1: Completion only (recommended for beginners)**

```bash
llama-server --model qwen2.5-coder-7b.Q4_K_M.gguf --port 8080 --ctx-size 32768
```

**Path 2: Completion + RAG incremental indexing**

```bash
# Terminal 1: completion server (port 8080)
llama-server --model qwen2.5-coder-7b.Q4_K_M.gguf --port 8080 --ctx-size 32768

# Terminal 2: embedding server (port 8089, auto-started by plugin)
llama-server --model bge-small-en-v1.5-q8_0.gguf --embedding --port 8089
```

### Start/Stop Scripts (optional)

Configure scripts to start/stop the model from the status bar:

```batch
@echo off
start "llama-server" /B llama-server --model C:\models\qwen.gguf --port 8080 --ctx-size 32768
```

### Embedding Server Auto-Start

When RAG is enabled, the plugin automatically extracts the built-in 35MB `bge-small` model and starts the embedding server (port 8089 by default). No manual setup required.

## Build

```bash
.\gradlew.bat build         # compile + test
.\gradlew.bat runIde        # launch sandbox IDE
.\gradlew.bat buildPlugin   # package ZIP to build/distributions/
```

Requirements: JDK 17, Gradle 8.10.2 (wrapper included), IntelliJ Platform 2023.3+ (sinceBuild=233, untilBuild=261.*).

## Key Features

- **Dual backend**: Local llama.cpp or cloud DeepSeek API
- **Cancellable HTTP**: `sendAsync` + `suspendCancellableCoroutine`, old requests cancel immediately
- **Multi-layer context pipeline**: RAG vector search, AST code graph, cross-file references, line-boundary truncation, all merged into a single prompt
- **AST code graph**: Tree-sitter JNI parsing for 30+ languages, builds symbol tables with call/inheritance edges, BFS traversal from cursor symbol
- **Incremental RAG indexing**:
  - Project open → SQLite schema migration → profile validation → warm up in-memory index → READY
  - Zero embedding requests for unchanged files (by size + mtime + content hash)
  - Chunk-level vector reuse: unchanged code blocks keep old embeddings
  - File-level all-or-nothing: failed chunks preserve the old file index
  - Hot completion path: zero SQLite calls, reads pre-formatted cache
  - Background prefetch delayed by 500ms, prioritized below completion
  - Priority: completion > RAG query > bulk indexing
- **Result sanitization**: Removes special tokens, code fences, control chars, suffix duplicates
- **Configuration validation**: Full field validation, auto-normalization of corrupted state
- **Circuit breaker**: 3 consecutive failures → exponential backoff (2s → 60s)
- **Status bar**: Connection state indicator with click-to-retry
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
| Enable code graph | ❌ | AST-based symbol call graph |
| Enable RAG | ❌ | Vector index project code |
| Incremental auto-index | ❌ | Warm up from SQLite on open, auto-index changes |
| Enable streaming | ❌ | SSE progressive ghost text |

## Project Structure

```
src/main/kotlin/com/llmidea/completion/
├── action/TriggerCompletionAction.kt
├── ast/
│   ├── AstNode.kt                    # AST node model (Class/Method/Field/Call/Import)
│   ├── AstExtractor.kt               # Pure-function AST extraction (regex/fallback)
│   ├── TreeSitterParser.kt           # Main parsing entry (JNI native → regex fallback)
│   ├── TreeSitterBridge.kt           # JNI bridge (native tree_sitter_jni)
│   └── TreeSitterLoader.kt           # Native library loader (.dll/.so/.dylib)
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
├── conn/
│   ├── LlamaConnectionService.kt
│   ├── ConnectionModels.kt
│   ├── ConnectionStateTransition.kt
│   ├── ConnectionStatusBarWidget.kt
│   ├── ConnectionStatusText.kt
│   └── ApiContextBuilder.kt
├── graph/
│   ├── CodeGraph.kt                  # Code graph data model (symbols + edges)
│   ├── GraphBuilder.kt              # AST → code graph builder
│   └── CodeGraphService.kt          # App-level service (cache / query)
└── rag/
    ├── EmbeddingClient.kt           # llama.cpp /embedding HTTP client
    ├── EmbeddingServerRunner.kt     # Embedded embedding process manager
    ├── EmbeddingStore.kt            # SQLite vector store (persistence + warm-up)
    ├── InMemoryVectorIndex.kt       # In-memory vector index (AtomicReference, per-file shards)
    ├── CodeIndexer.kt               # Incremental code indexer (file-level all-or-nothing)
    ├── RagIndexProfile.kt           # Index profile (model + dimension + chunker version)
    ├── EmbeddingScheduler.kt        # Priority scheduler (completion > query > index)
    ├── RagProjectIndexService.kt    # Project lifecycle (warm-up / VFS listener / reconcile)
    ├── RagRetriever.kt              # RAG retrieval entry (prefetch/cache)
    ├── RagFormatter.kt              # Retrieval result formatter
    └── RagAutoIndexActivity.kt      # Trigger project index service on startup
```

## Model Selection

### Local (llama.cpp)

| Model | Use | Notes |
|-------|-----|-------|
| **Qwen2.5-Coder-7B Base** (Q4_K_M, ~4.4GB) | Default | Native FIM training, clean inline completions |
| Qwen2.5-Coder-7B-Instruct | Alternative | FIM tokens work but SFT tends to add more comments |

### Cloud (DeepSeek API)

| Model | Price (input/output, per million tokens) | Notes |
|-------|------------------------------------------|-------|
| `deepseek-v4-flash` | $0.14 / $0.28 | Cheap, sufficient for completion |
| `deepseek-v4-pro` | $0.435 / $0.87 | 3x price, stronger reasoning |

## Connection Status

IDE status bar widget:

| Icon | State | Meaning |
|------|-------|---------|
| `Llama …` | UNKNOWN | Initial / not probed |
| `Llama ⟳` | CONNECTING | Probing |
| `Llama ✓` | READY | Server available |
| `Llama ✗` | OFFLINE | Unreachable / timeout |
| `Llama ⚠` | ERROR | Protocol error / HTTP 5xx |

Circuit breaker: 3 consecutive failures → exponential backoff (2s → 60s). Click to reset or open settings.