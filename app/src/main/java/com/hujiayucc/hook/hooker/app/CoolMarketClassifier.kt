package com.hujiayucc.hook.hooker.app

internal object CoolMarketClassifier {
    private val sponsorValues = setOf("sponsorCard", "sponsorForSearch", "sponsorMiniCard")

    fun isReplyAd(
        type: String?,
        flag: String?,
        id: String?,
        sponsorType: String?,
        extra: Any?
    ): Boolean {
        val markers = listOf(type, flag, id, sponsorType, extra?.toString())
            .filterNotNull()
            .joinToString(" ")
            .lowercase()
        return isSponsorEntity(type, null) ||
            markers.contains("sponsor") ||
            markers.contains("advert") ||
            markers.contains("ad_native") ||
            markers.contains("adnative")
    }

    fun isSponsorEntity(type: String?, template: String?): Boolean {
        return type in sponsorValues || template in sponsorValues
    }

}
