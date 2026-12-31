package xyz.xszq.bot.service

import io.github.oshai.kotlinlogging.KotlinLogging
import xyz.xszq.bot.event.Event
import xyz.xszq.bot.event.GroupEvent
import xyz.xszq.bot.event.UserEvent
import java.io.File

/**
 * 黑名单管理器
 *
 * 启动与重载配置时从本地文件读取一次，运行期仅在变更时写回文件
 *
 * @param file 黑名单存储文件
 */
class Blacklist(
    private val file: File = File("./config/blacklist.txt")
) {
    private val logger = KotlinLogging.logger {}
    private val lock = Any()

    @Volatile
    private var users: Set<String> = emptySet()

    @Volatile
    private var groups: Set<String> = emptySet()

    /**
     * 从文件加载黑名单到内存
     */
    fun load() = synchronized(lock) {
        val loadedUsers = linkedSetOf<String>()
        val loadedGroups = linkedSetOf<String>()
        if (file.exists()) {
            runCatching {
                file.readLines(Charsets.UTF_8).forEach { raw ->
                    val line = raw.trim()
                    if (line.isEmpty() || line.startsWith("#"))
                        return@forEach
                    val parts = line.split(Regex("\\s+"), limit = 2)
                    if (parts.size != 2)
                        return@forEach
                    val id = parts[1].trim().uppercase()
                    if (!isValidOpenId(id))
                        return@forEach
                    when (parts[0].lowercase()) {
                        "user" -> loadedUsers.add(id)
                        "group" -> loadedGroups.add(id)
                    }
                }
            }.onFailure { e ->
                logger.warn(e) { "读取黑名单文件失败" }
            }
        }
        users = loadedUsers.toSet()
        groups = loadedGroups.toSet()
    }

    /**
     * 将用户 OpenID 加入黑名单并写入文件
     *
     * @param openId 用户 OpenID
     * @return 是否为新加入项
     */
    fun blockUser(openId: String): Boolean = synchronized(lock) {
        val id = openId.trim().uppercase()
        if (id in users)
            return@synchronized false
        users = users + id
        save()
        true
    }

    /**
     * 将群 OpenID 加入黑名单并写入文件
     *
     * @param openId 群 OpenID
     * @return 是否为新加入项
     */
    fun blockGroup(openId: String): Boolean = synchronized(lock) {
        val id = openId.trim().uppercase()
        if (id in groups)
            return@synchronized false
        groups = groups + id
        save()
        true
    }

    /**
     * 将用户 OpenID 移出黑名单并写入文件
     *
     * @param openId 用户 OpenID
     * @return 是否存在并成功移出
     */
    fun unblockUser(openId: String): Boolean = synchronized(lock) {
        val id = openId.trim().uppercase()
        if (id !in users)
            return@synchronized false
        users = users - id
        save()
        true
    }

    /**
     * 将群 OpenID 移出黑名单并写入文件
     *
     * @param openId 群 OpenID
     * @return 是否存在并成功移出
     */
    fun unblockGroup(openId: String): Boolean = synchronized(lock) {
        val id = openId.trim().uppercase()
        if (id !in groups)
            return@synchronized false
        groups = groups - id
        save()
        true
    }

    /**
     * 判断用户是否在黑名单中
     *
     * @param openId 用户 OpenID
     * @return 是否在黑名单中
     */
    fun isUserBlocked(openId: String): Boolean =
        openId.trim().uppercase() in users

    /**
     * 判断群是否在黑名单中
     *
     * @param openId 群 OpenID
     * @return 是否在黑名单中
     */
    fun isGroupBlocked(openId: String): Boolean =
        openId.trim().uppercase() in groups

    /**
     * 判断事件来源用户或群是否在黑名单中
     *
     * @param event 待检查事件
     * @return 是否命中黑名单
     */
    fun isBlocked(event: Event): Boolean {
        if (event is GroupEvent && isGroupBlocked(event.group.id))
            return true
        if (event is UserEvent && isUserBlocked(event.user.id))
            return true
        return false
    }

    private fun save() {
        runCatching {
            file.parentFile ?.mkdirs()
            val content = buildString {
                users.sorted().forEach { id ->
                    appendLine("user $id")
                }
                groups.sorted().forEach { id ->
                    appendLine("group $id")
                }
            }
            file.writeText(content, Charsets.UTF_8)
        }.onFailure { e ->
            logger.warn(e) { "写入黑名单文件失败" }
        }
    }

    companion object {
        private val OPENID_REGEX = Regex("^[0-9A-Fa-f]{32}$")

        /**
         * 校验是否为 32 位十六进制 OpenID
         *
         * @param openId 待校验 OpenID
         * @return 是否合法
         */
        fun isValidOpenId(openId: String): Boolean =
            OPENID_REGEX.matches(openId.trim())
    }
}