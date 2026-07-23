package com.llmidea.completion.ast

import com.google.gson.Gson
import com.intellij.openapi.diagnostic.logger

/**
 * Tree-sitter JNI 桥接层(Phase 1)。
 *
 * 通过 [external fun] 声明调用 [tree_sitter_jni] 原生库中的 JNI 函数,
 * 在 C 侧完成 tree-sitter 解析 + AST 遍历,返回 JSON 字符串,
 * Java 侧用 Gson 解析为 [TsNode] 树,再由 [TreeSitterParser] 转换为 [AstNode]。
 *
 * 原生库由 [TreeSitterLoader] 用 `System.load` 加载,
 * 各平台二进制在 `resources/native/<platform>/tree_sitter_jni.dll/.so/.dylib`。
 * 三端 C ABI 完全一致(zig 编译保证),Java 侧调用方式相同。
 *
 * JNI 函数签名(C 侧):
 * ```c
 * JNIEXPORT jstring Java_com_llmidea_completion_ast_TreeSitterBridge_parseNative(
 *     JNIEnv *env, jclass cls, jstring source, jstring language);
 * JNIEXPORT jboolean Java_com_llmidea_completion_ast_TreeSitterBridge_isAvailable(
 *     JNIEnv *env, jclass cls);
 * ```
 *
 * JSON 返回格式:
 * ```json
 * {"type":"program","startRow":0,"endRow":10,"startByte":0,"endByte":500,
 *  "text":"...","children":[{"type":"class_declaration",...}]}
 * ```
 */
object TreeSitterBridge {

    private val log = logger<TreeSitterBridge>()
    private val gson = Gson()

    /**
     * 解析源码,返回 AST JSON 字符串。
     *
     * @param source   源码文本(UTF-8)
     * @param language 语言名:"java" / "kotlin" / "python"
     * @return AST JSON 字符串;原生库未加载或解析失败时返回 null
     */
    fun parse(source: String, language: String): String? {
        return try {
            parseNative(source, language)
        } catch (e: UnsatisfiedLinkError) {
            log.warn("TreeSitterBridge.parseNative not available: ${e.message}")
            null
        } catch (e: Exception) {
            log.warn("TreeSitterBridge.parse failed: ${e.message}")
            null
        }
    }

    /**
     * 检查 JNI 桥接是否可用。
     */
    fun available(): Boolean {
        return try {
            isAvailable()
        } catch (_: UnsatisfiedLinkError) {
            false
        } catch (_: Exception) {
            false
        }
    }

    // ===== JNI 函数声明 =====
    // native fun 声明的方法名必须与 C 侧 JNIEXPORT 的函数名对应:
    //   Java_com_llmidea_completion_ast_TreeSitterBridge_parseNative
    //   Java_com_llmidea_completion_ast_TreeSitterBridge_isAvailable

    @JvmStatic
    private external fun parseNative(source: String, language: String): String

    @JvmStatic
    private external fun isAvailable(): Boolean

    // ===== JSON 解析 =====

    /**
     * Gson 反序列化用的 DTO,对应 C 侧 traverse_node 输出的 JSON。
     */
    data class TsNode(
        val type: String? = null,
        val startRow: Int = 0,
        val endRow: Int = 0,
        val startByte: Int = 0,
        val endByte: Int = 0,
        val text: String? = null,
        val children: List<TsNode>? = null
    )

    /**
     * 从 JSON 解析 AST 树。
     */
    fun parseJson(json: String): TsNode? {
        return try {
            gson.fromJson(json, TsNode::class.java)
        } catch (e: Exception) {
            log.warn("TreeSitterBridge JSON parse failed: ${e.message}")
            null
        }
    }
}
