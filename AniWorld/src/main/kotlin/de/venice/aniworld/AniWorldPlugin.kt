package de.venice.aniworld

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class AniWorldPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(AniWorldProvider())
    }
}
