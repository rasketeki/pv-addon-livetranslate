package dev.livetranslate

import net.fabricmc.api.ClientModInitializer
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents
import su.plo.voice.api.client.PlasmoVoiceClient

/**
 * Client entrypoint (Kotlin adapter): hands our add-on to Plasmo Voice's
 * client loader. The add-on transcribes + translates voice chat and prints
 * each line to the Minecraft chat and/or speech balloons (client-side only).
 */
object LiveTranslateMod : ClientModInitializer {

    private val addon = LiveTranslateAddon()

    override fun onInitializeClient() {
        PlasmoVoiceClient.getAddonsLoader().load(addon)

        // Expire speech balloons (rendering is handled by AvatarRendererMixin) and show
        // status messages that arrived before a world was loaded.
        ClientTickEvents.END_CLIENT_TICK.register {
            BalloonManager.tick()
            addon.flushNotices()
        }
    }

    /** Vertical gap between balloon lines (from config), used by the mixin. */
    @JvmStatic
    fun balloonLineSpacing(): Float = addon.balloonLineSpacing()
}
