# LLM Idea Completion

A JetBrains IDE inline code completion plugin powered by local llama.cpp inference or DeepSeek API.
Displays gray ghost text at the editor cursor, supporting multiple backends, streaming output, cross-file context, AST code graph, RAG retrieval-augmented generation, and candidate re-ranking.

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
        │   ApiContextBuilder ── assemble metadata / RAG / graph / cross-file context
        │   FimPromptBuilder  ── Qwen FIM prompt (prefix/suffix/middle)
        │   ContextTruncator  ── line-boundary + code-point-aware truncation
        │   ContextBudget     ── prefix/suffix/crossFile/nPredict budget allocation
        │   CrossFileContextGatherer  ── IMPORTS / SYMBOLS modes
        │   LlamaClient       ── POST /completion (cancellable, optional SSE streaming)
        │
        ├── DEEPSEEK_API:
        │   OpenAiFimClient   ── POST /beta/completions (Authorization: Bearer)
        │
        └── RANKING (optional):
            LogprobsClient    ── n_predict=0 token probability evaluation
            Ranker            ── multi-candidate sorting (logprobs / heuristic)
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
    ├── AST CodeGraph ── TreeSitterParser → AstExtractor → GraphBuilder
    │                     (AST parsing, symbol table, call/inheritance edges)
    │
    ├── RAG ── EmbeddingClient → EmbeddingStore → RagRetriever
    │           (code vectorization, SQLite vector store, cosine similarity search)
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
- **Multi-layer context pipeline**: AST code graph, RAG vector search, cross-file references, line-boundary truncation, all merged into a single prompt
- **AST code graph**: Tree-sitter JNI parsing for 30+ languages, builds symbol tables with call/inheritance edges, BFS traversal from cursor symbol
- **RAG retrieval**: Built-in bge-small embedding model (35MB), SQLite vector store, async prefetch with zero-latency cache lookup
- **Candidate ranking**: Parallel multi-candidate generation, logprobs evaluation (`n_predict=0`), average log-probability sorting, heuristic fallback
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
| Enable logprobs ranking | ❌ | n_predict=0 candidate evaluation |
| Candidates per request | `1` | Parallel candidates (1-5, LLAMA_CPP only) |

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
│   ├── LogprobsClient.kt            # Token probability evaluation (n_predict=0)
│   ├── Ranker.kt                    # Multi-candidate ranking
│   ├── Candidate.kt                 # Candidate data model (text + score + source)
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
    ├── EmbeddingStore.kt            # SQLite vector store (cosine similarity)
    ├── CodeIndexer.kt               # Project code indexer
    ├── RagRetriever.kt              # RAG retrieval entry (prefetch/cache)
    ├── RagFormatter.kt              # Retrieval result formatter
    └── RagAutoIndexActivity.kt      # Auto-index on startup
```