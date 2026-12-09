package com.michaelsebero.webpscreenshots;

import com.michaelsebero.webpscreenshots.webp.WebPLosslessEncoder;

import net.minecraft.client.Minecraft;
import net.minecraft.util.text.ITextComponent;
import net.minecraft.util.text.TextComponentString;
import net.minecraft.util.text.TextComponentTranslation;
import net.minecraft.util.text.event.ClickEvent;
import net.minecraftforge.client.event.ScreenshotEvent;
import net.minecraftforge.fml.common.eventhandler.EventPriority;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Intercepts Forge's {@link ScreenshotEvent}: instead of letting vanilla write a PNG, the
 * screenshot is encoded as lossless WebP on a background thread, so taking a screenshot
 * never stalls the game.
 */
public final class ScreenshotHandler {

    private final ExecutorService encoder = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "WebP Screenshot Encoder");
        t.setDaemon(true);
        t.setPriority(Thread.NORM_PRIORITY - 1);
        return t;
    });

    public ScreenshotHandler() {
        // The game ends with System.exit, which does not wait for worker threads:
        // finish any screenshot still being encoded before the JVM goes away.
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            encoder.shutdown();
            try {
                encoder.awaitTermination(30, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }, "WebP Screenshot Flush"));
    }

    // Lowest priority, and canceled events are skipped, so other mods that handle
    // screenshots themselves get the first say.
    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void onScreenshot(ScreenshotEvent event) {
        if (!WebPConfig.enabled) {
            return;
        }
        File pngFile = event.getScreenshotFile();
        BufferedImage image = event.getImage();
        if (pngFile == null || image == null || !pngFile.getName().toLowerCase(Locale.ROOT).endsWith(".png")) {
            return;
        }
        int width = image.getWidth();
        int height = image.getHeight();
        if (width > WebPLosslessEncoder.MAX_DIMENSION || height > WebPLosslessEncoder.MAX_DIMENSION) {
            WebPScreenshotsMod.LOG.info("Screenshot is {}x{}, larger than WebP allows; saving it as PNG", width, height);
            return;
        }

        File webpFile;
        try {
            webpFile = reserveWebpFile(pngFile);
        } catch (IOException e) {
            WebPScreenshotsMod.LOG.warn("Couldn't create a WebP screenshot file, saving as PNG", e);
            return;
        }

        int[] pixels = image.getRGB(0, 0, width, height, null, 0, width);
        boolean keepPng = WebPConfig.alsoKeepPng;
        encoder.execute(() -> save(image, pixels, width, height, webpFile, pngFile, keepPng));

        // Vanilla would now write the PNG; cancel that and show the usual chat message
        // (a canceled event reports its result message, see ScreenShotHelper.saveScreenshot).
        event.setCanceled(true);
        event.setResultMessage(new TextComponentTranslation("screenshot.success", fileLink(webpFile)));
    }

    private static void save(BufferedImage image, int[] pixels, int width, int height,
                             File webpFile, File pngFile, boolean keepPng) {
        try {
            long start = System.nanoTime();
            byte[] webp = WebPLosslessEncoder.encode(pixels, width, height);
            Files.write(webpFile.toPath(), webp);
            WebPScreenshotsMod.LOG.debug("Saved {} ({} bytes, {} ms)", webpFile.getName(), webp.length,
                    (System.nanoTime() - start) / 1_000_000);
            if (keepPng) {
                ImageIO.write(image, "png", pngFile);
            }
        } catch (Throwable t) {
            WebPScreenshotsMod.LOG.warn("Couldn't save screenshot as WebP, falling back to PNG", t);
            webpFile.delete();
            try {
                ImageIO.write(image, "png", pngFile);
                notifyPlayer(new TextComponentTranslation("webpscreenshots.failure", t.toString(), fileLink(pngFile)));
            } catch (Throwable t2) {
                WebPScreenshotsMod.LOG.warn("Couldn't save screenshot", t2);
                notifyPlayer(new TextComponentTranslation("screenshot.failure", t2.getMessage()));
            }
        }
    }

    /**
     * Picks "<same name>.webp", adding _2, _3, ... if taken, and creates the file right away so a
     * second screenshot in the same second can't claim the name while the first is still encoding.
     */
    private static File reserveWebpFile(File pngFile) throws IOException {
        File dir = pngFile.getParentFile();
        String name = pngFile.getName();
        String base = name.substring(0, name.length() - 4);
        for (int i = 1; ; i++) {
            File candidate = new File(dir, base + (i == 1 ? "" : "_" + i) + ".webp");
            if (candidate.createNewFile()) {
                return candidate;
            }
        }
    }

    private static ITextComponent fileLink(File file) {
        ITextComponent link = new TextComponentString(file.getName());
        link.getStyle().setClickEvent(new ClickEvent(ClickEvent.Action.OPEN_FILE, file.getAbsolutePath()));
        link.getStyle().setUnderlined(true);
        return link;
    }

    private static void notifyPlayer(ITextComponent message) {
        Minecraft mc = Minecraft.getMinecraft();
        mc.addScheduledTask(() -> {
            if (mc.ingameGUI != null) {
                mc.ingameGUI.getChatGUI().printChatMessage(message);
            }
        });
    }
}
