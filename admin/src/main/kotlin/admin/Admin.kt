package xyz.xszq.bot.admin

import com.sksamuel.hoplite.ConfigLoaderBuilder
import com.sksamuel.hoplite.ExperimentalHoplite
import com.sksamuel.hoplite.addFileSource
import xyz.xszq.bot.*
import xyz.xszq.bot.event.GroupMessageEvent
import xyz.xszq.bot.event.MessageEvent
import xyz.xszq.bot.message.Markdown
import xyz.xszq.bot.message.MessageChain
import xyz.xszq.bot.payload.AdminCheckRequest
import xyz.xszq.bot.payload.MsgType
import xyz.xszq.bot.payload.markdown.MarkdownData
import xyz.xszq.bot.service.Blacklist
import java.io.File
import java.util.*
import java.util.concurrent.ConcurrentHashMap

/**
 * 管理插件
 */
@Suppress("unused")
class Admin: Plugin(), AdminPlugin {
    lateinit var config: AdminConfig
    override lateinit var control: RuntimeControl
    private val pendingSubscribes = ConcurrentHashMap<String, String>()
    private val pendingMessages = ConcurrentHashMap<String, MutableList<MessageChain>>()
    @OptIn(ExperimentalHoplite::class)
    override suspend fun load() {
        config = ConfigLoaderBuilder.default()
            .addFileSource("./config/admin.yml")
            .withExplicitSealedTypes()
            .build()
            .loadConfigOrThrow<AdminConfig>()
        setRoute()

        logger.info { "[管理] 插件加载完成。" }
    }
    override suspend fun unload() {
        pendingSubscribes.values.forEach { id ->
            pluginLoader.subscribes.stop(id)
        }
    }
    private fun MessageEvent.isAdmin() = sender.id in config.admins

    /**
     * 缓存发送失败的消息，在该群下一条消息到来时补发
     */
    private fun queuePending(openid: String, chain: MessageChain) {
        pendingMessages.getOrPut(openid) { mutableListOf() }.add(chain)
        val subscribesAt = UUID.randomUUID().toString()
        pendingSubscribes[openid] = subscribesAt
        pluginLoader.subscribes.always(subscribesAt) {
            if (this is GroupMessageEvent && group.id == openid) {
                seq = 99
                pendingMessages.remove(openid) ?.forEach { msg ->
                    reply(msg)
                }
                pluginLoader.subscribes.stop(subscribesAt)
                pendingSubscribes.remove(openid)
            }
        }
    }
    /**
     * 注册路由
     */
    suspend fun setRoute() = route {
        // 其他插件校验管理员
        channel<AdminCheckRequest>("admin-check") { data ->
            data.deferred.complete(data.userId in config.admins)
        }
        // 以指定用户身份发送消息
        startsWith("sudo") { raw ->
            if (this !is GroupMessageEvent || !isAdmin())
                return@startsWith
            val parts = raw.split(" ", limit = 2).map(String::trim)
            if (parts.size < 2 || parts[0].isBlank() || parts[1].isBlank()) {
                reply("使用方法：sudo 用户OpenID 消息内容")
                return@startsWith
            }
            pluginLoader.subscribes.handle(GroupMessageEvent(
                bot = pluginLoader.bot,
                eventId = UUID.randomUUID().toString(),
                id = this.id,
                message = MessageChain(parts[1]),
                sender = Member(pluginLoader.bot, parts[0]),
                group = this.group
            ))
        }
        // 调试日志开关
        startsWith("log") {
            if (isAdmin()) {
                control.debugLog = !control.debugLog
                reply("调试日志已${if (control.debugLog) "开启" else "关闭"}。")
            }
        }
        // 重载所有插件
        startsWith("reload") { name ->
            if (isAdmin()) {
                handleReload(name)
            }
        }
        // 向指定群发送 Markdown 消息
        startsWith("msgmd") { raw ->
            if (isAdmin()) {
                val (openid, content) = raw.split(" ", limit = 2)
                val sent = bot.api.sendGroupMessage(
                    group = openid,
                    content = " ",
                    msgType = MsgType.MARKDOWN,
                    markdown = MarkdownData(content.trim()),
                    msgSeq = 99
                )
                val markdown = content.trim()
                if (sent) {
                    log(MessageChain(content))
                } else {
                    queuePending(openid, MessageChain(Markdown.create {
                        this.content = markdown
                    }))
                }
            }
        }
        // 向指定群发送文本消息
        startsWith("msg") { raw ->
            if (isAdmin()) {
                val (openid, content) = raw.split(" ", limit = 2)
                val sent = bot.api.sendGroupMessage(
                    group = openid,
                    content = content,
                    msgType = MsgType.TEXT,
                    msgSeq = 99
                )
                if (sent) {
                    log(MessageChain(content))
                } else {
                    queuePending(openid, MessageChain(content))
                }
            }
        }
        // 调试 Markdown 消息发送
        startsWith("markdown") { content ->
            if (isAdmin()) {
                val markdown = content.trim()
                reply(Markdown.create {
                    this.content = markdown
                })
            }
        }
        // 撤回指定群指定消息 ID 的消息
        startsWith("recall") { raw ->
            if (isAdmin()) {
                val (groupId, messageId) = raw.split(" ", limit = 2)
                if (bot.api.recallGroupMessage(groupId, messageId))
                    reply("撤回成功")
                else
                    reply("撤回失败")
            }
        }
        // 拉黑用户或群
        startsWith("block") { raw ->
            if (isAdmin()) {
                handleBlock(raw, block = true)
            }
        }
        // 解除拉黑用户或群
        startsWith("unblock") { raw ->
            if (isAdmin()) {
                handleBlock(raw, block = false)
            }
        }
    }

    private suspend fun MessageEvent.handleBlock(
        raw: String,
        block: Boolean
    ) {
        val cmd = if (block) "block" else "unblock"
        val parts = raw.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (parts.size != 2 || !Blacklist.isValidOpenId(parts[1])) {
            reply("使用方法：/$cmd user/group 32位OpenID")
            return
        }
        val target = parts[0].lowercase()
        val openId = parts[1].uppercase()
        when (target) {
            "user" -> {
                val changed = if (block) control.blockUser(openId) else control.unblockUser(openId)
                reply(when {
                    block && changed -> "已将用户 $openId 加入黑名单。"
                    block -> "用户 $openId 已在黑名单中。"
                    changed -> "已将用户 $openId 移出黑名单。"
                    else -> "用户 $openId 不在黑名单中。"
                })
            }
            "group" -> {
                val changed = if (block) control.blockGroup(openId) else control.unblockGroup(openId)
                reply(when {
                    block && changed -> "已将群 $openId 加入黑名单。"
                    block -> "群 $openId 已在黑名单中。"
                    changed -> "已将群 $openId 移出黑名单。"
                    else -> "群 $openId 不在黑名单中。"
                })
            }
            else -> reply("使用方法：/$cmd user/group 32位OpenID")
        }
    }

    private suspend fun MessageEvent.handleReload(
        name: String
    ) = when {
        name.isBlank() -> {
            pluginLoader.reloadAllPlugins()
            reply("重载所有插件完成。")
        }
        name == "config" -> {
            kotlin.runCatching {
                control.reloadConfig()
            }.onSuccess {
                reply("重载配置完成。")
            }.onFailure {
                reply("重载配置失败。")
                throw it
            }
        }
        else -> {
            File(pluginLoader.pluginDirectory).listFiles()?.firstOrNull {
                it.extension == "jar" && name in it.nameWithoutExtension
            }?.let {
                pluginLoader.loadOrUpdatePlugin(it, true)
                reply("重载插件完成。")
            } ?: run {
                reply("未找到相应插件。")
            }
        }
    }
}