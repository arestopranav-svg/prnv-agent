package com.prnv.agent

import android.os.Build

internal enum class AccessGuide {
    ANDROID, GALAXY_13, GALAXY_14, GALAXY_15, GALAXY_16, GALAXY_RECENT;

    companion object {
        fun current() = select(Build.MANUFACTURER, Build.BRAND, Build.VERSION.SDK_INT)

        // Choose a representative illustration, not an inferred One UI version.
        fun select(manufacturer: String, brand: String, sdk: Int): AccessGuide = when {
            !manufacturer.equals("samsung", true) && !brand.equals("samsung", true) -> ANDROID
            sdk <= 33 -> GALAXY_13
            sdk == 34 -> GALAXY_14
            sdk == 35 -> GALAXY_15
            sdk == 36 -> GALAXY_16
            else -> GALAXY_RECENT
        }
    }
}
