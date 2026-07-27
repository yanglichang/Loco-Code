# RAG 增量索引架构

## 目标

RAG 索引分为持久化、内存查询和后台维护三条链路:

```text
SQLite 持久化索引
        -> 项目启动预热
InMemoryVectorIndex
        -> 查询向量 topK 搜索
RAG 上下文缓存
        -> LlamaCompletionProvider
```

补全热路径不访问 SQLite,不等待项目索引,也不直接生成查询 embedding。

## 项目启动

`RagAutoIndexActivity` 启动项目级 `RagProjectIndexService`:

1. 注册 VFS 文件变化监听器,避免预热期间漏掉变化。
2. 打开项目对应的 SQLite 数据库。
3. 执行 schema 迁移和 embedding profile 校验。
4. 把有效代码块和向量加载到 `InMemoryVectorIndex`。
5. 将项目 RAG 状态切换为 `READY`。
6. 开启持续增量索引时,扫描 content roots 并与文件清单比较。
7. 大小和修改时间未变化的文件直接跳过,不会读取 PSI 或请求 embedding。

数据库预热不需要 embedding server。只有发现新增或变化的代码块时才启动服务。

## 数据库存储

schema version 2 包含三张主表:

| 表 | 用途 |
|---|---|
| `rag_meta` | embedding profile、向量维度等索引元数据 |
| `indexed_files` | 文件大小、修改时间、内容 Hash 和语言 |
| `code_chunks` | 代码块、代码 Hash、行号和 embedding 向量 |

旧版无 `ordinal` 字段的 `code_chunks` 会重命名为
`code_chunks_legacy_v1_N`,不会把模型身份未知的旧向量直接加载到新索引。

embedding profile 当前由模型名、归一化方式和 chunker 版本组成。profile 变化时
清空 active v2 数据并后台重建,防止不同向量空间混用。向量维度也会持久化并在
写入和预热时校验。

## 增量判断

每个文件按以下顺序判断:

```text
size + modifiedAt 相同
        -> 完全跳过

元数据变化
        -> 读取源码并计算 SHA-256

contentHash 相同
        -> 只更新文件元数据

contentHash 不同
        -> 重新分块
        -> 按 chunk codeHash 复用旧向量
        -> 只生成缺失向量
```

文件更新采用 all-or-nothing 语义。任意新 chunk embedding 失败时保留完整旧文件
索引,不会提交部分结果。

## 文件变化

`RagProjectIndexService` 监听 `VirtualFileManager.VFS_CHANGES`:

1. 普通内容变化按路径合并,750ms 后只索引受影响文件。
2. 删除、移动和重命名触发项目清单 reconcile。
3. 删除文件会同时删除 SQLite、内存文件段和 RAG 查询缓存。
4. 项目关闭时取消项目协程并清除项目查询缓存。

项目扫描使用 `ProjectFileIndex.iterateContent`,只遍历 content roots,自动跳过
excluded、build 和 library 目录。

## 内存搜索

`InMemoryVectorIndex` 使用 `AtomicReference` 保存不可变的按文件 Map。单文件更新
只替换对应文件段,不会让整个项目向量缓存失效。

搜索行为:

1. 验证查询和文档向量维度、有限值及非零范数。
2. 过滤当前文件,避免把当前代码重复放入 prompt。
3. 使用固定大小 `PriorityQueue` 维护 topK。
4. 复杂度为 `O(N log K)`,不对全部候选完整排序。

## 查询链路

补全请求只读取已有格式化 RAG 缓存:

```text
LlamaCompletionProvider
        -> O(1) 读取缓存
        -> 非阻塞提交 prefetch
        -> 立即请求代码补全模型
```

后台 prefetch 生成当前光标附近代码的查询向量,随后直接搜索内存索引。第一次没有
缓存时普通补全不等待 RAG;结果供后续补全使用。没有可用 RAG 文本时不会预占
prefix/suffix 上下文预算。

索引和查询始终访问专用 embedding server,不会在服务离线时回退到代码补全模型。

## 优先级

`EmbeddingScheduler` 定义以下优先级:

```text
本地代码补全 > RAG 查询 embedding > 批量索引 embedding
```

索引请求按 chunk 串行执行。存在活跃代码补全或等待中的 RAG 查询时,不会启动新
的索引 embedding。查询 prefetch 延迟 500ms,优先让代码补全进入模型请求阶段。

## 手工重建

设置页“重建索引”使用项目级索引服务串行执行 `force=true` 全量重建,不会与启动
reconcile 或 VFS 增量任务并行。自动索引设置文案为“启用持续增量索引”。

当前版本的手工重建仍在 active schema 上逐文件原子替换。后续如需整个项目级的
一键回滚,可再增加 BUILDING/ACTIVE generation 切换。

## 失败降级

| 故障 | 行为 |
|---|---|
| SQLite 预热失败 | RAG 状态置 `ERROR`,普通补全继续 |
| embedding server 离线 | 保留旧索引,后台稍后重试 |
| 单个 chunk 失败 | 整个文件不提交,保留旧文件版本 |
| 非法或混合维度向量 | 拒绝加载/写入,对应文件等待重建 |
| 项目关闭 | 取消索引和查询任务,释放内存缓存 |

## 验收标准

1. 未修改项目重启时,代码 embedding 请求数为 0。
2. embedding server 关闭时仍能从 SQLite 完成内存预热。
3. 补全热路径 SQL 调用数为 0。
4. 修改一个文件只处理该文件。
5. 修改一个代码块只生成该块缺失的 embedding。
6. 删除文件后 SQLite 和内存同时删除。
7. 索引失败时旧索引保持完整。
8. 查询只扫描内存向量。
9. 后台索引不会在活跃补全期间启动新的 embedding 请求。
