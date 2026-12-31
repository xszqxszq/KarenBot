package xyz.xszq.bot

/**
 * 运行时控制，管理插件与 core 交互的界面
 */
@Suppress("unused")
interface RuntimeControl {
    /**
     * 调试日志开关
     */
    var debugLog: Boolean

    /**
     * 重载 Bot 相关配置
     */
    fun reloadConfig()

    /**
     * 将用户 OpenID 加入黑名单
     *
     * @param openId 用户 OpenID
     * @return 是否为新加入项
     */
    fun blockUser(openId: String): Boolean

    /**
     * 将群 OpenID 加入黑名单
     *
     * @param openId 群 OpenID
     * @return 是否为新加入项
     */
    fun blockGroup(openId: String): Boolean

    /**
     * 将用户 OpenID 移出黑名单
     *
     * @param openId 用户 OpenID
     * @return 是否存在并成功移出
     */
    fun unblockUser(openId: String): Boolean

    /**
     * 将群 OpenID 移出黑名单
     *
     * @param openId 群 OpenID
     * @return 是否存在并成功移出
     */
    fun unblockGroup(openId: String): Boolean
}