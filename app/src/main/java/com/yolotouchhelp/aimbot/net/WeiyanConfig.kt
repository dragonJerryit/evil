package com.yolotouchhelp.aimbot.net

/**
 * 微验后台参数。后台「应用配置 ID」= APPID。
 * 加密类型：RC4(hex + GBK)；公告接口 api/?id=notice 无需签名。
 */
object WeiyanConfig {
    const val HOST = "wy.llua.cn"

    /** V2 接口（版本更新）：POST https://wy.llua.cn/v2/{apitoken}，body 为加密后的 id=调用ID */
    const val V2_HOST = "http://wy.llua.cn/v2/"

    /** V2 请求令牌（后台「安全配置 / API 令牌」里的那串） */
    const val V2_API_TOKEN = "ca8134e3ac262bc263ed58507ccaa4fd"

    /** V2 版本接口调用 ID（后台 API 列表里「更新」那条的调用ID） */
    const val V2_UPDATE_CALL_ID = "6EC9ECEAFB2"
    const val APP_ID = "86147"
    const val APP_KEY = "BqAA9ukHfUbFh8QB"
    const val RC4_KEY = "j6T18z4Ue2686147"

    /**
     * 公告接口 id（已验证可用）。
     *
     * 版本推送有两种方式：
     * 1. 在公告里加一行：[update] 1.0.80 | https://下载地址 | 更新说明
     * 2. 后台「更新配置」配好后，把 API 调用 ID 填到 UPDATE_API_ID
     */
    const val NOTICE_API_ID = "notice"

    /**
     * 版本更新接口 id：后台「API 列表」里若配置了更新接口，把调用 ID 填这里。
     * 留空则只走公告里的 [update] 标记（当前可用）。
     */
    const val UPDATE_API_ID = ""

    /** 强制更新弹窗里的联系方式 */
    const val QQ_GROUP = "1048037623"
    const val TELEGRAM_URL = "https://t.me/Xunleiai"
}
