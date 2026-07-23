# Tree-sitter 原生库编译指南

## 概述

本插件使用自编译的 Tree-sitter 原生库进行 AST 分析。由于官方 Java 绑定 (jtreesitter) 需要 JDK 23+ (Panama FFM API)，而本项目固定在 JDK 17 (IntelliJ 2023.3.8)，因此采用自编译原生库 + 自写 JNI 桥接的方案。

## 降级策略

**原生库不存在时，插件正常运行，仅 AST/Graph 功能降级为正则提取。** `TreeSitterLoader` 检测到库不存在时标记 `loadFailed`，`TreeSitterParser` 自动回退到 `AstExtractor.extractFromSource`（正则退化提取）。

## 需要编译的库

| 库名 | 用途 |
|------|------|
| `tree_sitter` | Tree-sitter 核心解析库 |
| `tree_sitter_java` | Java 语言语法 |
| `tree_sitter_kotlin` | Kotlin 语言语法 |
| `tree_sitter_python` | Python 语言语法 |

## 输出目录

编译产物放在 `src/main/resources/native/<platform>/` 下：

```
src/main/resources/native/
├── windows-x86_64/
│   ├── tree_sitter.dll
│   ├── tree_sitter_java.dll
│   ├── tree_sitter_kotlin.dll
│   └── tree_sitter_python.dll
├── linux-x86_64/
│   ├── libtree_sitter.so
│   ├── libtree_sitter_java.so
│   ├── libtree_sitter_kotlin.so
│   └── libtree_sitter_python.so
└── darwin-x86_64/
    ├── libtree_sitter.dylib
    ├── libtree_sitter_java.dylib
    ├── libtree_sitter_kotlin.dylib
    └── libtree_sitter_python.dylib
```

## 编译步骤 (Windows x86_64)

### 前置环境

- CMake 3.20+
- Visual Studio 2022 (含 C++ 工作负载) 或 MinGW-w64
- Git

### 1. 克隆 Tree-sitter 核心库

```bash
git clone https://github.com/tree-sitter/tree-sitter.git
cd tree-sitter
```

### 2. 编译核心库 (Windows DLL)

```bash
mkdir build && cd build
cmake -G "Visual Studio 17 2022" -A x64 \
    -DCMAKE_WINDOWS_EXPORT_ALL_SYMBOLS=ON \
    -DBUILD_SHARED_LIBS=ON ..
cmake --build . --config Release
```

产物: `build/bin/Release/tree_sitter.dll`

### 3. 编译语言语法库

每个语言语法库需要单独编译。以 Java 为例：

```bash
git clone https://github.com/tree-sitter/tree-sitter-java.git
cd tree-sitter-java
mkdir build && cd build
cmake -G "Visual Studio 17 2022" -A x64 \
    -DCMAKE_WINDOWS_EXPORT_ALL_SYMBOLS=ON \
    -DBUILD_SHARED_LIBS=ON ..
cmake --build . --config Release
```

产物: `build/bin/Release/tree_sitter_java.dll`

对 `tree-sitter-kotlin` 和 `tree-sitter-python` 重复此步骤。

### 4. 复制产物

```bash
cp tree-sitter/build/bin/Release/tree_sitter.dll \
    src/main/resources/native/windows-x86_64/
cp tree-sitter-java/build/bin/Release/tree_sitter_java.dll \
    src/main/resources/native/windows-x86_64/
# ... 同理复制其他语言库
```

## Linux x86_64 编译

```bash
cmake -DBUILD_SHARED_LIBS=ON ..
make -j$(nproc)
# 产物: libtree_sitter.so
```

## macOS 编译

```bash
cmake -DBUILD_SHARED_LIBS=ON ..
make -j$(sysctl -n hw.ncpu)
# 产物: libtree_sitter.dylib
```

## JNI 桥接层 (TODO)

当前 JNI 桥接层尚未实现，`TreeSitterParser` 在原生库可用时仍降级到正则提取。

实现 JNI 桥接需要：
1. 编写 `TreeSitterBridge.c`，实现 `Java_com_llmidea_completion_ast_TreeSitterBridge_parse` 等 JNI 函数
2. 编译为 JNI 桥接库 `tree_sitter_bridge.dll/.so/.dylib`
3. 在 Kotlin 中声明 `external fun parse(source: String, language: String): Long`

## 当前状态

- [x] 正则退化提取 (`AstExtractor.extractFromSource`)
- [x] 原生库加载框架 (`TreeSitterLoader`)
- [x] 平台检测与降级
- [ ] Windows x86_64 原生库编译产物
- [ ] JNI 桥接层
- [ ] Linux/macOS 原生库编译产物

## 验证

原生库加载状态在 IDE 日志 (`Help → Show Log in Explorer`) 中可见：
- 成功: `Tree-sitter 原生库加载成功(平台=windows-x86_64)`
- 失败: `Tree-sitter: 加载 xxx 失败: ...` 或 `Tree-sitter: 当前平台不支持,跳过加载`
- 不存在: `Tree-sitter: native/windows-x86_64/xxx.dll 不存在,跳过`
