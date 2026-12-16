package com.hujiayucc.hook.hooker.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CoolMarketClassifierTest {
    @Test fun sponsorCardsCanBeIdentifiedByTypeOrTemplate() {
        assertTrue(CoolMarketClassifier.isSponsorEntity("sponsorMiniCard", null))
        assertTrue(CoolMarketClassifier.isSponsorEntity(null, "sponsorForSearch"))
        assertFalse(CoolMarketClassifier.isSponsorEntity("feed", "header"))
    }

    @Test fun replyMarkerMatchingIgnoresCaseAndHandlesAbsentFields() {
        assertTrue(CoolMarketClassifier.isReplyAd(null, "AD_NATIVE", null, null, null))
        assertTrue(CoolMarketClassifier.isReplyAd(null, null, null, null, "Sponsor"))
        assertFalse(CoolMarketClassifier.isReplyAd("FeedReply", null, "123", null, null))
        assertFalse(CoolMarketClassifier.isReplyAd(null, null, null, null, null))
    }
}
