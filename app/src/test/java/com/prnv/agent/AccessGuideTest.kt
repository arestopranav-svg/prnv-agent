package com.prnv.agent

import org.junit.Assert.assertEquals
import org.junit.Test

class AccessGuideTest {
    @Test fun galaxyUsesMostRecentExampleFromAndroid17() {
        assertEquals(AccessGuide.GALAXY_RECENT, AccessGuide.select("SAMSUNG", "other", 37))
        assertEquals(AccessGuide.GALAXY_RECENT, AccessGuide.select("unknown", "samsung", 38))
    }

    @Test fun galaxyUsesTheMatchingMenuAndIconFamily() {
        assertEquals(AccessGuide.GALAXY_13, AccessGuide.select("Samsung", "other", 33))
        assertEquals(AccessGuide.GALAXY_14, AccessGuide.select("other", "SAMSUNG", 34))
        assertEquals(AccessGuide.GALAXY_15, AccessGuide.select("Samsung", "samsung", 35))
        assertEquals(AccessGuide.GALAXY_16, AccessGuide.select("Samsung", "samsung", 36))
    }

    @Test fun androidVersionAloneDoesNotImplyOneUi() {
        for (sdk in 33..38) {
            assertEquals(AccessGuide.ANDROID, AccessGuide.select("Google", "google", sdk))
            assertEquals(AccessGuide.ANDROID, AccessGuide.select("unknown", "unknown", sdk))
        }
    }
}
