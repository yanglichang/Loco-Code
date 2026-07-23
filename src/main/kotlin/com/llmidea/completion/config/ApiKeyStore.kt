package com.llmidea.completion.config

import com.intellij.credentialStore.CredentialAttributes
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.ServiceManager
import com.intellij.openapi.diagnostic.logger

/**
 * API key 安全存储(第五阶段)。
 *
 * 不走 [CompletionSettings] 的 PersistentStateComponent(会明文落盘到 XML),
 * 而是用 IntelliJ 平台原生 [PasswordSafe]:
 *  - 底层走 Windows Credential Manager / macOS Keychain / 临时文件(Linux);
 *  - `llm-idea-completion.xml` 里不会出现 API key。
 *
 * IC 2023.3 的 PasswordSafe API 用 [CredentialAttributes] 封装 service+account。
 */
@Service
class ApiKeyStore {

    private val log = logger<ApiKeyStore>()

    /**
     * 从系统 keystore 读取 API key。
     * @return key 明文;未存储或读取失败返回 null。
     */
    fun load(): String? {
        return try {
            PasswordSafe.instance.getPassword(credentialAttributes())
        } catch (e: Exception) {
            log.warn("Unable to read API key from PasswordSafe: ${e.message}")
            null
        }
    }

    /**
     * 保存 API key 到系统 keystore。
     * 传入空字符串时等价于 [clear]。
     */
    fun save(apiKey: String) {
        val key = apiKey.trim()
        if (key.isEmpty()) {
            clear()
            return
        }
        PasswordSafe.instance.setPassword(credentialAttributes(), key)
    }

    /** 从 keystore 删除 API key(不存在时无操作)。 */
    fun clear() {
        PasswordSafe.instance.setPassword(credentialAttributes(), null)
    }

    private fun credentialAttributes(): CredentialAttributes {
        return CredentialAttributes(SERVICE_NAME, ACCOUNT_NAME)
    }

    companion object {
        /** keystore 条目的 service 名称(插件内部固定)。 */
        private const val SERVICE_NAME = "llm-idea-completion"
        /** keystore 条目的 account 名称。 */
        private const val ACCOUNT_NAME = "deepseek-api-key"

        /** 快捷入口:获取应用级实例。 */
        val instance: ApiKeyStore
            get() = ServiceManager.getService(ApiKeyStore::class.java)
    }
}
