package com.example.bountyhud;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.network.chat.Component;

import java.util.function.DoubleConsumer;
import java.util.function.DoubleFunction;

public class BountySettingsScreen extends Screen {

    private static final int W = 200;
    private static final int ROW = 22;

    private final Screen parent;
    private int paletteRowY;

    public BountySettingsScreen(Screen parent) {
        super(Component.literal("Bounty HUD Settings"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        int left = this.width / 2 - W / 2;
        int y = 30;

        // Scale
        addRenderableWidget(new Setting(left, y, W, "Scale", 0.5, 2.0, BountyConfig.scale,
            v -> BountyConfig.scale = Math.round(v * 20f) / 20f,
            v -> String.format("%.2fx", Math.round(v * 20f) / 20f)));
        y += ROW;

        // Placement (corner)
        addRenderableWidget(Button.builder(anchorText(), btn -> {
            BountyConfig.Anchor[] all = BountyConfig.Anchor.values();
            BountyConfig.anchor = all[(BountyConfig.anchor.ordinal() + 1) % all.length];
            btn.setMessage(anchorText());
        }).bounds(left, y, W, 20).build());
        y += ROW;

        // Offsets
        addRenderableWidget(new Setting(left, y, W, "Offset X", 0, 300, BountyConfig.offX,
            v -> BountyConfig.offX = (int) Math.round(v), v -> Integer.toString((int) Math.round(v))));
        y += ROW;
        addRenderableWidget(new Setting(left, y, W, "Offset Y", 0, 300, BountyConfig.offY,
            v -> BountyConfig.offY = (int) Math.round(v), v -> Integer.toString((int) Math.round(v))));
        y += ROW;

        // Palette
        paletteRowY = y;
        addRenderableWidget(Button.builder(paletteText(), btn -> {
            BountyConfig.Palette[] all = BountyConfig.Palette.values();
            BountyConfig.palette = all[(BountyConfig.palette.ordinal() + 1) % all.length];
            btn.setMessage(paletteText());
        }).bounds(left, y, W, 20).build());
        y += ROW;

        // Custom hue (used by the "Custom Hue" palette)
        addRenderableWidget(new Setting(left, y, W, "Custom Hue", 0, 1, BountyConfig.hue,
            v -> BountyConfig.hue = (float) v, v -> Integer.toString((int) Math.round(v * 360)) + "\u00b0"));
        y += ROW;

        // Sounds
        addRenderableWidget(Button.builder(soundText(), btn -> {
            BountyConfig.sounds = !BountyConfig.sounds;
            btn.setMessage(soundText());
        }).bounds(left, y, W, 20).build());
        y += ROW;

        // Test + clear
        addRenderableWidget(Button.builder(Component.literal("Add Test Bounty"),
            btn -> BountyHudClient.addBounty("TestDummy", 5_000_000L))
            .bounds(left, y, W / 2 - 2, 20).build());
        addRenderableWidget(Button.builder(Component.literal("Clear Bounties"),
            btn -> BountyHudClient.BOUNTIES.clear())
            .bounds(left + W / 2 + 2, y, W / 2 - 2, 20).build());
        y += ROW;

        // Done
        addRenderableWidget(Button.builder(Component.literal("Done"), btn -> onClose())
            .bounds(left, y, W, 20).build());
    }

    private Component anchorText() {
        return Component.literal("Placement: " + BountyConfig.anchor.label);
    }

    private Component paletteText() {
        return Component.literal("Palette: " + BountyConfig.palette.label);
    }

    private Component soundText() {
        return Component.literal("Sounds: " + (BountyConfig.sounds ? "ON" : "OFF"));
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float delta) {
        super.extractRenderState(g, mouseX, mouseY, delta);

        String title = "Bounty HUD Settings";
        g.text(this.font, title, this.width / 2 - this.font.width(title) / 2, 14, 0xFFFFFFFF, true);

        // Swatches for the selected palette, beside the palette button
        BountyConfig.Palette p = BountyConfig.palette;
        if (p != BountyConfig.Palette.TIER) {
            int sx = this.width / 2 + W / 2 + 14;
            int sy = paletteRowY + 5;
            int[] cols = {0xFF000000 | (p.bg & 0xFFFFFF), p.colorA(), p.colorB(), p.moneyColor()};
            for (int i = 0; i < cols.length; i++) {
                g.fill(sx + i * 12 - 1, sy - 1, sx + i * 12 + 11, sy + 11, 0xFFFFFFFF);
                g.fill(sx + i * 12, sy, sx + i * 12 + 10, sy + 10, cols[i]);
            }
        }
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        if (BountyHudClient.SETTINGS_KEY != null && BountyHudClient.SETTINGS_KEY.matches(event)) {
            onClose();
            return true;
        }
        return super.keyPressed(event);
    }

    @Override
    public void onClose() {
        if (this.minecraft != null) this.minecraft.gui.setScreen(parent);
    }

    @Override
    public void removed() {
        BountyConfig.save();
    }

    /** Slider that maps 0..1 onto [min, max] and writes through a setter. */
    private static class Setting extends AbstractSliderButton {
        private final String name;
        private final double min;
        private final double max;
        private final DoubleConsumer setter;
        private final DoubleFunction<String> format;

        Setting(int x, int y, int w, String name, double min, double max, double current,
                DoubleConsumer setter, DoubleFunction<String> format) {
            super(x, y, w, 20, Component.empty(), (current - min) / (max - min));
            this.name = name;
            this.min = min;
            this.max = max;
            this.setter = setter;
            this.format = format;
            updateMessage();
        }

        private double real() {
            return min + (max - min) * this.value;
        }

        @Override
        protected void updateMessage() {
            setMessage(Component.literal(name + ": " + format.apply(real())));
        }

        @Override
        protected void applyValue() {
            setter.accept(real());
        }
    }
}
