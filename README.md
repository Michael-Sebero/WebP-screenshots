# WebP Screenshots

A Minecraft Forge 1.12.2 mod (client-side) that saves screenshots as **lossless WebP** instead of PNG.
The pixels are identical to what vanilla would have saved; the files are just smaller.

## How it works

- Hooks Forge's `ScreenshotEvent` (no mixins/coremods), so F2 and any mod that saves screenshots
  through vanilla's `ScreenShotHelper` are covered.
- Encodes with a built-in, pure-Java lossless WebP (VP8L) encoder: no native libraries, works on
  Windows, macOS and Linux.
- Encoding happens on a background thread, so taking a screenshot never stalls the game.
  The usual "Saved screenshot as ..." chat link points at the `.webp` file.
- If encoding fails for any reason, the screenshot is saved as a normal PNG instead.
- Screenshots larger than 16384 pixels on a side (the WebP limit) are saved as PNG.

## Results

Across 13 real 854x480 screenshots, the WebP files were **72% of the PNG size** on average
(28% smaller), close to Google's libwebp at its default settings (also 72%). Individual
screenshots ranged from 53% to 108% of the PNG size; heavy, varied scenes gain the most.

Encoding time (background thread): about 0.3 s at 854x480, 2 s at 1080p, 7 s at 4K.

## Config

`config/webpscreenshots.cfg`, also editable from Mods > WebP Screenshots > Config:

- `enabled` (default `true`): turn WebP saving off to get vanilla PNGs again.
- `alsoKeepPng` (default `false`): also write a PNG copy next to each WebP.

## Building

```
./gradlew build
```

The jar is written to `build/libs/`. Gradle and RetroFuturaGradle need Java 25 to run
(`JAVA_HOME=/path/to/jdk25 ./gradlew build`); the mod itself is compiled for Java 8.
