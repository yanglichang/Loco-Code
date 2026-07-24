# 补全性能优化实施计划

## 范围

本次只处理以下四项：

1. 按当前 llama-server 协议修复 embedding 响应解析。
2. 将 Code Graph 解析移出补全热路径。
3. 合并流式输出，减少重复清洗和 UI 刷新。
4. 增加贯穿 Provider、ConnectionService 和 Client 的补全调用日志。

本次不修改 RAG 首次全量索引及后续增量索引的触发策略，也不兼容旧 embedding 响应格式。

## 1. Embedding 响应解析

只接受当前 llama-server 返回的结构：

```json
[
  {
    "index": 0,
    "embedding": [
      [0.1, 0.2]
    ]
  }
]
```

解析要求：

- 顶层必须是非空数组。
- 必须存在 `index == 0` 的结果。
- `embedding` 必须是非空二维数组。
- 取第一条向量，向量不能为空。
- 向量元素必须是有限数值，不能包含 NaN 或 Infinity。
- 其他格式返回包含明确原因的 `ProtocolError`。
- 日志仅记录结果、错误类型与向量维度，不记录向量和响应正文。

测试覆盖正常响应、空数组、缺失 index 0、空 embedding、空向量、非法数值和损坏 JSON。

## 2. Code Graph 异步缓存

补全热路径只查询缓存，不允许同步复制和解析整个文件：

```text
补全触发
  -> 查询 Graph 缓存
  -> 立即请求模型
  -> 后台合并调度 Graph 刷新，供后续补全使用
```

实现要求：

- 将同步 `relatedSymbols()` 拆为缓存查询和异步刷新。
- Provider 读取缓存后触发后台刷新；首次无缓存时本次补全不携带 Graph。
- modification stamp 变化后延迟约 1 秒刷新。
- 同一文件只保留一个刷新任务，新变化替换旧任务。
- 文件文本通过可取消读任务复制，Tree-sitter 在读锁外解析。
- 解析完成后再次检查 stamp，过期结果不写缓存。
- 相同文件版本解析失败后负缓存，未修改前不重复解析。
- 项目关闭或插件卸载时取消刷新任务。

## 3. 流式输出批处理

- 第一段安全内容立即展示。
- 后续内容满足“累计约 12-16 字符、等待约 30ms、收到 Done”任一条件时刷新。
- 每批只执行一次增量清洗，不再每个模型 chunk 重扫累计内容。
- Done 时刷新剩余内容并执行最终完整清洗。
- 文档过期或 Flow 取消后清空待发送内容并停止 UI 更新。
- 记录模型原始 chunk 数和实际 UI emit 数。

测试覆盖首段立即输出、字符阈值、时间阈值、Done、特殊 token 跨 chunk、文档过期和取消。

## 4. 端到端调用日志

Provider 创建唯一 `requestId`，并传入 `FimRequestData`，贯穿：

```text
trigger -> snapshot -> cross_file -> rag_cache -> graph_cache -> prompt
-> request_start -> first_token -> stream_done -> sanitize -> done/cancelled/stale/error
```

最终摘要至少包含：

- 自动或手动触发、backend、streaming。
- snapshot、cross-file、RAG、Graph 和总前处理耗时。
- Graph/RAG 缓存命中。
- 首 token 延迟、生成耗时、清洗耗时和总耗时。
- rawChunks、uiEmits、rawChars、outputChars。
- content、empty、cancelled、stale 或错误分类。

日志不得包含代码、Prompt、文件路径、embedding 向量、API Key 或 HTTP 响应正文。

## 实施顺序

1. 建立统一 requestId 和耗时记录结构。
2. 修复 embedding 解析并补测试。
3. 将 Graph 改为缓存查询和后台刷新。
4. 增加流式批处理器。
5. 补齐调用链日志。
6. 运行定向测试、完整测试和构建。

## 验收标准

- 不再出现 `Expected BEGIN_OBJECT but was BEGIN_ARRAY`。
- RAG 初次索引可正常生成并持久化向量。
- 补全请求不等待 Tree-sitter/Graph 解析。
- Graph 未准备好时补全仍正常发送。
- 同一文件版本最多解析一次。
- 流式第一段立即显示，`uiEmits` 相比 `rawChunks` 至少降低约 70%。
- 新请求或文档变化后旧流不再更新 UI。
- 同一 requestId 可关联整条调用链并区分前处理、TTFT、生成和 UI 延迟。
- `.\gradlew.bat test` 与 `.\gradlew.bat build` 全部通过。

## 执行结果（2026-07-24）

- [x] 严格按当前二维数组协议解析 embedding，旧对象格式明确拒绝。
- [x] Code Graph 改为热路径只查缓存、后台延迟解析，并按文件版本合并与负缓存。
- [x] 流式清洗/UI 更新改为首段立即、后续 16 字符或约 30ms 合并刷新。
- [x] Provider、ConnectionService、LlamaClient 使用同一 requestId 输出阶段与耗时日志。
- [x] 新增 embedding、Graph 缓存和流式刷新策略测试。
- [x] `.\gradlew.bat test` 通过。
- [x] `.\gradlew.bat build` 通过。
