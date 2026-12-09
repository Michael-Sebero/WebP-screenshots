package com.michaelsebero.webpscreenshots;

import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.event.FMLPreInitializationEvent;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

@Mod(modid = WebPScreenshotsMod.MODID, name = WebPScreenshotsMod.NAME, version = WebPScreenshotsMod.VERSION,
        acceptedMinecraftVersions = "[1.12.2]", clientSideOnly = true)
public class WebPScreenshotsMod {
    public static final String MODID = "webpscreenshots";
    public static final String NAME = "WebP Screenshots";
    public static final String VERSION = "1.0.0";
    public static final Logger LOG = LogManager.getLogger(NAME);

    @Mod.EventHandler
    public void preInit(FMLPreInitializationEvent event) {
        MinecraftForge.EVENT_BUS.register(new ScreenshotHandler());
    }
}
