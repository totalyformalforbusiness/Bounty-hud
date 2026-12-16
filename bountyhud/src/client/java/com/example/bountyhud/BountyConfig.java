package com.example.bountyhud;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.util.Mth;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

/** User settings, saved to config/bountyhud.properties. */
public final class BountyConfig {
    private BountyConfig() {}

    public enum Anchor {
        TOP_RIGHT("Top Right", true, true),
        TOP_LEFT("Top Left", false, true),
        BOTTOM_RIGHT("Bottom Right", true, false),
        BOTTOM_LEFT("Bottom Left", false, false);

        final String label;
        final boolean right;
        final boolean top;

        Anchor(String label, boolean right, boolean top) {
            this.label = label;
            this.right = right;
            this.top = top;
        }
    }

    public enum Palette {
        //                label            bg          colorA      colorB      label       money
        TIER("Tier Colors",       0,          0,          0,          0,          0),
        CHRISTMAS("Christmas",    0xDD0E3B1F, 0xFFE23D3D, 0xFF2FBF5B, 0xFFFFFFFF, 0xFFFFD84A),
        CANDY_CANE("Candy Cane",  0xDD2A0A12, 0xFFFFFFFF, 0xFFE23D3D, 0xFFFF6B6B, 0xFFFFFFFF),
        FROST("Frosty Night",     0xDD0B1B33, 0xFF8FD3FF, 0xFFFFFFFF, 0xFF8FD3FF, 0xFFDFF4FF),
        GOLDEN("Golden Gift",     0xDD2A1F05, 0xFFFFC83D, 0xFFFFF0B0, 0xFFFFC83D, 0xFFFFF0B0),
        CUSTOM("Custom Hue",      0xDD101018, 0,          0,          0,          0);

        final String label;
        final int bg;
        private final int a, b, lbl, money;

        Palette(String label, int bg, int a, int b, int lbl, int money) {
            this.label = label;
            this.bg = bg;
            this.a = a;
            this.b = b;
            this.lbl = lbl;
            this.money = money;
        }

        int colorA() {
            return this == CUSTOM ? hueColor(hue, 0.85f) : a;
        }

        int colorB() {
            return this == CUSTOM ? hueColor(hue, 0.35f) : b;
        }

        int labelColor() {
            return this == CUSTOM ? colorA() : lbl;
        }

        int moneyColor() {
            return this == CUSTOM ? colorB() : money;
        }
    }

    // ---- settings ----
    public static float scale = 1.0f;            // 0.5 - 2.0
    public static Anchor anchor = Anchor.TOP_RIGHT;
    public static int offX = 0;                   // extra inset from the anchored edge (px)
    public static int offY = 0;
    public static Palette palette = Palette.TIER;
    public static float hue = 0.0f;               // used by Palette.CUSTOM (0..1)
    public static boolean sounds = true;

    static int hueColor(float h, float sat) {
        return 0xFF000000 | Mth.hsvToRgb(h - (float) Math.floor(h), sat, 1f);
    }

    private static Path file() {
        return FabricLoader.getInstance().getConfigDir().resolve("bountyhud.properties");
    }

    public static void load() {
        Path p = file();
        if (!Files.exists(p)) return;
        Properties pr = new Properties();
        try (InputStream in = Files.newInputStream(p)) {
            pr.load(in);
        } catch (IOException e) {
            return;
        }
        try {
            scale = Mth.clamp(Float.parseFloat(pr.getProperty("scale", "1.0")), 0.5f, 2.0f);
            offX = Mth.clamp(Integer.parseInt(pr.getProperty("offX", "0")), 0, 300);
            offY = Mth.clamp(Integer.parseInt(pr.getProperty("offY", "0")), 0, 300);
            hue = Mth.clamp(Float.parseFloat(pr.getProperty("hue", "0.0")), 0f, 1f);
            sounds = Boolean.parseBoolean(pr.getProperty("sounds", "true"));
            anchor = Anchor.valueOf(pr.getProperty("anchor", "TOP_RIGHT"));
            palette = Palette.valueOf(pr.getProperty("palette", "TIER"));
        } catch (RuntimeException e) {
            // bad value in the file: keep whatever was parsed so far, defaults for the rest
        }
    }

    public static void save() {
        Properties pr = new Properties();
        pr.setProperty("scale", Float.toString(scale));
        pr.setProperty("offX", Integer.toString(offX));
        pr.setProperty("offY", Integer.toString(offY));
        pr.setProperty("hue", Float.toString(hue));
        pr.setProperty("sounds", Boolean.toString(sounds));
        pr.setProperty("anchor", anchor.name());
        pr.setProperty("palette", palette.name());
        try (OutputStream out = Files.newOutputStream(file())) {
            pr.store(out, "Bounty HUD settings");
        } catch (IOException ignored) {
            // not fatal; settings just won't persist
        }
    }
}
