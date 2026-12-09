package com.michaelsebero.webpscreenshots;

import net.minecraftforge.common.config.Config;
import net.minecraftforge.common.config.ConfigManager;
import net.minecraftforge.fml.client.event.ConfigChangedEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;

/** Settings, editable from the Mods menu or config/webpscreenshots.cfg. */
@Config(modid = WebPScreenshotsMod.MODID)
public final class WebPConfig {

    @Config.Comment("Save screenshots as lossless WebP. When false, screenshots are saved as PNG like vanilla.")
    public static boolean enabled = true;

    @Config.Comment("Also keep a PNG copy next to every WebP screenshot.")
    public static boolean alsoKeepPng = false;

    private WebPConfig() {
    }

    @Mod.EventBusSubscriber(modid = WebPScreenshotsMod.MODID)
    public static final class Sync {
        @SubscribeEvent
        public static void onConfigChanged(ConfigChangedEvent.OnConfigChangedEvent event) {
            if (WebPScreenshotsMod.MODID.equals(event.getModID())) {
                ConfigManager.sync(WebPScreenshotsMod.MODID, Config.Type.INSTANCE);
            }
        }
    }
}
