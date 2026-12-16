package com.example.bountyhud;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.hud.VanillaHudElements;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.util.Mth;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;

import static net.fabricmc.fabric.api.client.command.v2.ClientCommands.argument;
import static net.fabricmc.fabric.api.client.command.v2.ClientCommands.literal;

public class BountyHudClient implements ClientModInitializer {

    // ------------------------------------------------------------------
    // Tiers (amounts are raw dollars: 1_000_000 = 1M)
    // ------------------------------------------------------------------
    enum Tier {
        NONE(0L, "WANTED", 0xFFCC2222, 0),
        FIREWORKS(1_000_000L, "WANTED", 0xFFFF9F43, 3600),
        LIGHTNING(10_000_000L, "ELECTRIFIED", 0xFF5CB8FF, 2200),
        NUKE(25_000_000L, "DETONATED", 0xFFFF4A1C, 5000),
        GALAXY(50_000_000L, "COSMIC", 0xFFA66BFF, 6000),
        DISCO(150_000_000L, "DISCO FEVER", 0xFFFF5CE1, 7000),
        INSANE(500_000_000L, "!! LEGENDARY !!", 0xFFFFFFFF, 13500);

        final long min;
        final String label;
        final int color;
        final long duration; // how long the screen-wide intro effect lasts (ms)

        Tier(long min, String label, int color, long duration) {
            this.min = min;
            this.label = label;
            this.color = color;
            this.duration = duration;
        }
    }

    static Tier tierFor(long amount) {
        Tier[] v = Tier.values();
        for (int i = v.length - 1; i >= 0; i--) {
            if (amount >= v[i].min) return v[i];
        }
        return Tier.NONE;
    }

    record Bounty(String target, long amount, long created, Tier tier, long seed) {}

    static final List<Bounty> BOUNTIES = new ArrayList<>();
    static KeyMapping SETTINGS_KEY;

    // Layout / animation constants (user-adjustable settings live in BountyConfig)
    private static final int BOX_W = 150;
    private static final int BOX_H = 26;
    private static final int GAP = 4;
    private static final int MARGIN = 6;
    private static final long SLIDE_MS = 450;
    private static final long FLASH_MS = 1800;

    // ------------------------------------------------------------------
    // Init + commands
    // ------------------------------------------------------------------
    @Override
    public void onInitializeClient() {
        BountyConfig.load();

        KeyMapping.Category category = KeyMapping.Category.register(
            Identifier.fromNamespaceAndPath("bountyhud", "main"));
        SETTINGS_KEY = KeyMappingHelper.registerKeyMapping(new KeyMapping(
            "key.bountyhud.settings", 92, category));
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            while (SETTINGS_KEY.consumeClick()) {
                if (client.gui.screen() == null) client.gui.setScreen(new BountySettingsScreen(null));
            }
        });

                ClientReceiveMessageEvents.GAME.register((message, overlay) -> {
            if (!overlay) onServerMessage(message.getString());
        });
        HudElementRegistry.attachElementBefore(VanillaHudElements.CHAT,
            Identifier.fromNamespaceAndPath("bountyhud", "bounties"), this::render);

        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> {
            LiteralArgumentBuilder<FabricClientCommandSource> root = literal("bountyhud");

            // /bountyhud add <player> <amount>   (amount accepts 500k, 5m, 1.5b, or plain numbers)
            root.then(literal("add")
                .then(argument("player", StringArgumentType.word())
                    .then(argument("amount", StringArgumentType.word())
                        .executes(ctx -> {
                            String p = StringArgumentType.getString(ctx, "player");
                            String raw = StringArgumentType.getString(ctx, "amount");
                            long amt;
                            try {
                                amt = parseAmount(raw);
                            } catch (Exception e) {
                                ctx.getSource().sendError(Component.literal("Bad amount: " + raw + " (try 500k, 5m, 1.5b)"));
                                return 0;
                            }
                            if (amt <= 0) {
                                ctx.getSource().sendError(Component.literal("Amount must be positive"));
                                return 0;
                            }
                            addBounty(p, amt);
                            ctx.getSource().sendFeedback(Component.literal("Bounty added: " + p + " " + fmt(amt)));
                            return 1;
                        }))));

            // /bountyhud preview <fireworks|lightning|nuke|galaxy|disco|insane>
            LiteralArgumentBuilder<FabricClientCommandSource> preview = literal("preview");
            for (Tier t : Tier.values()) {
                if (t == Tier.NONE) continue;
                preview.then(literal(t.name().toLowerCase(Locale.ROOT)).executes(ctx -> {
                    addBounty("TestDummy", t.min);
                    ctx.getSource().sendFeedback(Component.literal("Previewing " + t.name() + " (" + fmt(t.min) + ")"));
                    return 1;
                }));
            }
            root.then(preview);

            root.then(literal("remove")
                .then(argument("player", StringArgumentType.word())
                    .executes(ctx -> {
                        String p = StringArgumentType.getString(ctx, "player");
                        BOUNTIES.removeIf(b -> b.target().equalsIgnoreCase(p));
                        ctx.getSource().sendFeedback(Component.literal("Removed bounties on " + p));
                        return 1;
                    })));

            root.then(literal("settings").executes(ctx -> {
                Minecraft.getInstance().execute(
                    () -> Minecraft.getInstance().gui.setScreen(new BountySettingsScreen(null)));
                return 1;
            }));

            root.then(literal("clear").executes(ctx -> {
                BOUNTIES.clear();
                ctx.getSource().sendFeedback(Component.literal("Cleared all bounties"));
                return 1;
            }));

            dispatcher.register(root);
        });
    }

        // Matches: "Zen1000 added $ 5M to your bounty."
    private static final Pattern BOUNTY_MSG = Pattern.compile(
        "^\\s*(\\S+) added \\$\\s*([0-9][0-9.,]*[KkMmBb]?) to your bounty\\.?\\s*$");

    static void onServerMessage(String text) {
        Matcher m = BOUNTY_MSG.matcher(text);
        if (!m.matches()) return;
        long amt;
        try {
            amt = parseAmount(m.group(2).replace(",", ""));
        } catch (Exception e) {
            return;
        }
        if (amt <= 0) return;
        Minecraft mc = Minecraft.getInstance();
        String me = mc.player != null ? mc.player.getName().getString() : "You";
        mc.execute(() -> addBounty(me, amt));
    }
    static void addBounty(String player, long amount) {
        long created = System.currentTimeMillis();
        Tier tier = tierFor(amount);
        BOUNTIES.add(new Bounty(player, amount, created, tier, created ^ ((long) player.hashCode() << 20)));
        playSpawnSound(tier);
    }

    private static void playSpawnSound(Tier t) {
        if (!BountyConfig.sounds) return;
        // If a constant below is a RegistryEntry on your version, append .value()
        SoundEvent s = switch (t) {
            case FIREWORKS -> SoundEvents.FIREWORK_ROCKET_LAUNCH;
            case LIGHTNING -> SoundEvents.LIGHTNING_BOLT_THUNDER;
            case NUKE -> SoundEvents.WARDEN_SONIC_BOOM;
            case GALAXY -> SoundEvents.END_PORTAL_SPAWN;
            case DISCO -> SoundEvents.UI_TOAST_CHALLENGE_COMPLETE;
            case INSANE -> SoundEvents.WITHER_SPAWN;
            default -> null;
        };
        if (s != null) {
            Minecraft.getInstance().getSoundManager().play(SimpleSoundInstance.forUI(s, 1.0f, 0.8f));
        }
    }

    // ------------------------------------------------------------------
    // Render entry
    // ------------------------------------------------------------------
    private void render(GuiGraphicsExtractor c, DeltaTracker tick) {
        Minecraft mc = Minecraft.getInstance();
        if (BOUNTIES.isEmpty()) return;

        Font font = mc.font;
        int W = mc.getWindow().getGuiScaledWidth();
        int H = mc.getWindow().getGuiScaledHeight();
        long now = System.currentTimeMillis();
        float s = BountyConfig.scale;
        int Wv = Math.round(W / s);
        int Hv = Math.round(H / s);

        // Pass 1: the boxes (scaled by the user's setting)
        c.pose().pushMatrix();
        c.pose().scale(s, s);
        for (int i = 0; i < BOUNTIES.size(); i++) {
            drawBox(c, font, BOUNTIES.get(i), i, Wv, Hv, now);
        }
        c.pose().popMatrix();

        // Pass 2: screen-wide intro effects on top
        for (int i = 0; i < BOUNTIES.size(); i++) {
            Bounty b = BOUNTIES.get(i);
            long age = now - b.created();
            if (age >= b.tier().duration) continue;
            int[] pos = boxPos(i, 1f, Wv, Hv);
            float bx = (pos[0] + BOX_W / 2f) * s;
            float by = (pos[1] + BOX_H / 2f) * s;
            switch (b.tier()) {
                case FIREWORKS -> fireworks(c, W, H, age, b.seed(), 4);
                case LIGHTNING -> lightning(c, W, H, age, b.seed(), bx, by);
                case NUKE -> nuke(c, W, H, age);
                case GALAXY -> galaxy(c, W, H, age);
                case DISCO -> disco(c, W, H, age);
                case INSANE -> insane(c, font, W, H, age, b);
                default -> {}
            }
        }
    }

    // ------------------------------------------------------------------
    // The bounty box (persistent, per-tier styling)
    // ------------------------------------------------------------------
    // Box position in "virtual" (pre-scale) coordinates. ease: 0 = off-screen, 1 = settled.
    private static int[] boxPos(int i, float ease, int Wv, int Hv) {
        BountyConfig.Anchor a = BountyConfig.anchor;
        int x;
        int slide = Math.round(ease * (BOX_W + MARGIN + BountyConfig.offX));
        if (a.right) x = Wv - slide;
        else x = -BOX_W + slide;
        int y;
        if (a.top) y = MARGIN + BountyConfig.offY + i * (BOX_H + GAP);
        else y = Hv - MARGIN - BountyConfig.offY - BOX_H - i * (BOX_H + GAP);
        return new int[] {x, y};
    }

    private static void drawBox(GuiGraphicsExtractor c, Font font, Bounty b, int i, int Wv, int Hv, long now) {
        long age = now - b.created();
        Tier tier = b.tier();

        float t = clamp01(age / (float) SLIDE_MS);
        int[] pos = boxPos(i, easeOut(t), Wv, Hv);
        int x = pos[0];
        int y = pos[1];
        if (tier == Tier.INSANE) {
            x += Math.round((noise((int) (now / 35)) - 0.5f) * 4);
            y += Math.round((noise((int) (now / 35) + 777) - 0.5f) * 4);
        }

        int border = tier.color;
        int fill = 0xCC111111;
        switch (tier) {
            case LIGHTNING -> {
                if (noise((int) (now / 60)) > 0.7f) border = 0xFFFFFFFF;
                fill = 0xDD0A1220;
            }
            case NUKE -> {
                border = lerp(0xFFAA1100, 0xFFFFB000, 0.5f + 0.5f * Mth.sin(now / 140f));
                fill = 0xDD2A0A05;
            }
            case GALAXY -> {
                border = lerp(0xFF6B3BFF, 0xFF3BB6FF, 0.5f + 0.5f * Mth.sin(now / 500f));
                fill = 0xEE0B0620;
            }
            case DISCO -> {
                border = rgb(now / 1200f);
                fill = 0xDD140A1E;
            }
            case INSANE -> {
                border = rgb(now / 400f);
                fill = 0xEE000000;
            }
            default -> {}
        }
        BountyConfig.Palette pal = BountyConfig.palette;
        boolean themed = pal != BountyConfig.Palette.TIER && tier != Tier.INSANE;
        if (themed) {
            border = ((now / 450) % 2 == 0) ? pal.colorA() : pal.colorB(); // blinking "string lights" border
            fill = pal.bg;
        }
        if (age < FLASH_MS) {
            border = lerp(border, 0xFFFFFFFF, 0.5f + 0.5f * Mth.sin(age / 90f));
        }

        int bw = tier == Tier.INSANE ? 2 : 1;
        c.fill(x - bw, y - bw, x + BOX_W + bw, y + BOX_H + bw, border);
        c.fill(x, y, x + BOX_W, y + BOX_H, fill);

        // Inner animated decoration, clipped to the box
        c.enableScissor(x, y, x + BOX_W, y + BOX_H);
        switch (tier) {
            case FIREWORKS -> sparkles(c, x, y, now);
            case LIGHTNING -> miniArc(c, x, y, now, b.seed());
            case GALAXY -> miniGalaxy(c, x, y, now);
            case DISCO -> miniDisco(c, x, y, now);
            case INSANE -> {
                miniGalaxy(c, x, y, now);
                miniDisco(c, x, y, now);
                sparkles(c, x, y, now);
            }
            default -> {}
        }
        if (themed) {
            if (pal != BountyConfig.Palette.GOLDEN && pal != BountyConfig.Palette.CUSTOM) snow(c, x, y, now);
            if (pal == BountyConfig.Palette.CHRISTMAS) lights(c, x, y, now);
        }
        c.disableScissor();

        int accent = tier == Tier.INSANE ? rgb(now / 300f) : themed ? pal.colorA() : tier.color;
        if (themed) { // candy-cane striped accent bar
            for (int k = 0; k < BOX_H; k += 6) {
                c.fill(x, y + k, x + 3, Math.min(y + k + 6, y + BOX_H), ((k / 6) % 2 == 0) ? pal.colorA() : pal.colorB());
            }
        } else {
            c.fill(x, y, x + 3, y + BOX_H, accent);
        }
        int labelColor = themed ? pal.labelColor() : accent;
        c.text(font, tier.label, x + 8, y + 4, labelColor, true);
        c.text(font, b.target(), x + 8, y + 15, 0xFFFFFFFF, true);

        String money = fmt(b.amount());
        int moneyColor = tier == Tier.INSANE ? rgb(now / 250f + 0.5f) : themed ? pal.moneyColor() : 0xFFFFD84A;
        c.text(font, money, x + BOX_W - font.width(money) - 6, y + 15, moneyColor, true);
    }

    // ---- in-box decorations ----

    private static void sparkles(GuiGraphicsExtractor c, int x, int y, long now) {
        for (int i = 0; i < 8; i++) {
            float ph = (now / 600f + noise(i * 7)) % 1f;
            int sx = x + (int) (noise(i * 7 + 1) * BOX_W);
            int sy = y + (int) (noise(i * 7 + 2) * BOX_H);
            float a = (float) Math.sin(ph * Math.PI);
            int col = withAlpha(rgb(noise(i * 7 + 3) + now / 2000f), a);
            c.fill(sx, sy - 2, sx + 1, sy + 3, col);
            c.fill(sx - 2, sy, sx + 3, sy + 1, col);
        }
    }

    // Falling snow inside the box
    private static void snow(GuiGraphicsExtractor c, int x, int y, long now) {
        for (int i = 0; i < 14; i++) {
            float speed = 22 + i * 3;
            int sx = x + (int) (noise(i * 5) * BOX_W + Mth.sin(now / 700f + i) * 3);
            int sy = y + (int) ((now / speed + noise(i * 5 + 1) * BOX_H) % BOX_H);
            int s = noise(i * 5 + 2) > 0.7f ? 2 : 1;
            c.fill(sx, sy, sx + s, sy + s, withAlpha(0xFFFFFFFF, 0.85f));
        }
    }

    // A strand of twinkling Christmas lights along the top edge of the box
    private static void lights(GuiGraphicsExtractor c, int x, int y, long now) {
        int[] cols = {0xFFE23D3D, 0xFF2FBF5B, 0xFFFFD84A, 0xFF4DA6FF};
        c.fill(x, y, x + BOX_W, y + 1, 0xFF1A1A1A); // wire
        for (int px = x + 6, k = 0; px < x + BOX_W - 4; px += 14, k++) {
            float tw = 0.55f + 0.45f * Mth.sin(now / 260f + k * 1.7f);
            int col = withAlpha(cols[Math.floorMod(k + (int) (now / 700), cols.length)], tw);
            c.fill(px, y + 1, px + 3, y + 4, col);
        }
    }

    private static void miniArc(GuiGraphicsExtractor c, int x, int y, long now, long seed) {
        if ((now / 400) % 3 == 0) return; // intermittent
        Random r = new Random(seed + now / 110);
        float px = x, py = y + 2;
        while (px < x + BOX_W) {
            float nx = px + 10 + r.nextInt(8);
            float ny = y + 1 + r.nextInt(5);
            line(c, px, py, nx, ny, 1, 0xFF9FD8FF, 1);
            px = nx;
            py = ny;
        }
    }

    private static void miniGalaxy(GuiGraphicsExtractor c, int x, int y, long now) {
        for (int i = 0; i < 14; i++) {
            int sx = x + (int) (noise(i * 3) * BOX_W);
            int sy = y + (int) (noise(i * 3 + 1) * BOX_H);
            float tw = 0.3f + 0.7f * Math.abs(Mth.sin(now / 300f + i));
            c.fill(sx, sy, sx + 1, sy + 1, withAlpha(0xFFFFFFFF, tw));
        }
        float cx = x + BOX_W * 0.62f, cy = y + BOX_H / 2f;
        for (int arm = 0; arm < 2; arm++) {
            for (int j = 0; j < 22; j++) {
                float f = j / 22f;
                float ang = arm * (float) Math.PI + f * 4f + now / 900f;
                float rad = f * BOX_W * 0.33f;
                int px = (int) (cx + Mth.cos(ang) * rad);
                int py = (int) (cy + Mth.sin(ang) * rad * 0.4f);
                int col = lerp(0xFFFFE9A0, 0xFFB06BFF, f);
                c.fill(px, py, px + 2, py + 2, withAlpha(col, 0.85f));
            }
        }
    }

    private static void miniDisco(GuiGraphicsExtractor c, int x, int y, long now) {
        for (int k = 0; k < 4; k++) {
            int px = x + (int) ((now / 12 + k * 37) % (BOX_W + 30)) - 15;
            c.fill(px, y, px + 14, y + BOX_H, withAlpha(rgb(now / 1000f + k * 0.25f), 0.22f));
        }
    }

    // ------------------------------------------------------------------
    // Screen-wide effects. Each takes `age` in ms since the effect started.
    // ------------------------------------------------------------------

    // 1M-10M: rockets launch from the bottom and burst into falling sparks
    private static void fireworks(GuiGraphicsExtractor c, int W, int H, long age, long seed, int count) {
        for (int k = 0; k < count; k++) {
            long t = age - k * 450L;
            if (t < 0 || t > 2200) continue;
            Random r = new Random(seed * 31 + k);
            float tx = W * (0.15f + r.nextFloat() * 0.7f);
            float ty = H * (0.12f + r.nextFloat() * 0.35f);
            float hue = r.nextFloat();
            if (t < 600) {
                float p = easeOut(t / 600f);
                int y = (int) (H - (H - ty) * p);
                c.fill((int) tx - 1, y, (int) tx + 1, y + 8, 0xFFFFE9A0);
                c.fill((int) tx - 1, y + 8, (int) tx + 1, y + 16, withAlpha(0xFFFF9933, 0.4f));
            } else {
                float bt = (t - 600) / 1000f;
                float fade = 1f - (t - 600) / 1600f;
                for (int i = 0; i < 40; i++) {
                    float ang = (float) (i / 40.0 * Math.PI * 2) + r.nextFloat() * 0.2f;
                    float spd = 60 + r.nextFloat() * 60;
                    int px = (int) (tx + Mth.cos(ang) * spd * bt);
                    int py = (int) (ty + Mth.sin(ang) * spd * bt + 45 * bt * bt);
                    c.fill(px, py, px + 2, py + 2, withAlpha(rgb(hue + (i % 3) * 0.08f), fade));
                }
            }
        }
    }

    // 10M-25M: screen flashes and jagged bolts strike the bounty box
    private static void lightning(GuiGraphicsExtractor c, int W, int H, long age, long seed, float tx, float ty) {
        if (age < 0 || age > 2200) return;
        float flash = 0;
        if (age < 250) flash = 0.7f * (1 - age / 250f);
        else if (age > 600 && age < 760) flash = 0.4f * (1 - (age - 600) / 160f);
        else if (age > 1000 && age < 1100) flash = 0.3f * (1 - (age - 1000) / 100f);
        if (flash > 0) c.fill(0, 0, W, H, withAlpha(0xFFDDEEFF, flash));

        if (age < 1500 && (age / 70) % 4 != 3) {
            Random r = new Random(seed + (age / 140) * 7919L);
            float sx = tx + (r.nextFloat() - 0.5f) * 240;
            bolt(c, sx, 0, tx, ty, r, 14, 3, true);
            for (int i = 0; i < 8; i++) { // impact sparks
                int px = (int) (tx + (r.nextFloat() - 0.5f) * 40);
                int py = (int) (ty + (r.nextFloat() - 0.5f) * 30);
                c.fill(px, py, px + 2, py + 2, 0xFFFFFFAA);
            }
        }
    }

    private static void bolt(GuiGraphicsExtractor c, float x1, float y1, float x2, float y2, Random r,
                             int segs, int thick, boolean branches) {
        float[] xs = new float[segs + 1];
        float[] ys = new float[segs + 1];
        xs[0] = x1;
        ys[0] = y1;
        for (int i = 1; i <= segs; i++) {
            float f = i / (float) segs;
            xs[i] = x1 + (x2 - x1) * f + (i < segs ? (r.nextFloat() - 0.5f) * 55f : 0);
            ys[i] = y1 + (y2 - y1) * f;
        }
        for (int i = 0; i < segs; i++)
            line(c, xs[i], ys[i], xs[i + 1], ys[i + 1], thick + 6, withAlpha(0xFF66AAFF, 0.22f), 3);
        for (int i = 0; i < segs; i++)
            line(c, xs[i], ys[i], xs[i + 1], ys[i + 1], thick, 0xFFFFFFFF, 1);
        if (branches) {
            for (int k = 0; k < 2; k++) {
                int m = 2 + r.nextInt(Math.max(1, segs - 4));
                bolt(c, xs[m], ys[m], xs[m] + (r.nextFloat() - 0.5f) * 180f,
                    ys[m] + 60 + r.nextFloat() * 90f, r, 5, 2, false);
            }
        }
    }

    // 25M-50M: white-out, shockwave, and a growing mushroom cloud
    private static void nuke(GuiGraphicsExtractor c, int W, int H, long age) {
        if (age < 0 || age > 5000) return;
        float fade = age > 3800 ? 1f - (age - 3800) / 1200f : 1f;
        int cx = W / 2;
        int ground = (int) (H * 0.82f);

        c.fill(0, 0, W, H, withAlpha(0xFF000000, 0.30f * fade));
        float g = easeOut(clamp01((age - 200) / 2800f));

        if (age < 3200) { // flattened shockwave ring on the ground
            float rr = (age / 3200f) * W * 0.6f;
            float ra = 1f - age / 3200f;
            for (int a = 0; a < 360; a += 3) {
                float rad = (float) Math.toRadians(a);
                int px = cx + (int) (Mth.cos(rad) * rr);
                int py = ground + (int) (Mth.sin(rad) * rr * 0.16f);
                c.fill(px, py, px + 3, py + 3, withAlpha(0xFFFFFFFF, ra * 0.8f));
            }
        }

        disc(c, cx, ground, (int) (30 + 120 * g), (int) (6 + 10 * g), withAlpha(0xFF6B4A2B, 0.9f * fade));

        int stemH = (int) (H * 0.45f * g);
        int stemW = (int) (10 + 12 * g);
        for (int row = 0; row < stemH; row++) {
            float f = row / (float) Math.max(1, stemH);
            int col = lerp(0xFFFF8A1F, 0xFF4A4A4A, f);
            int w = stemW + (int) (6 * (1 - f));
            c.fill(cx - w / 2, ground - row - 1, cx + w / 2, ground - row, withAlpha(col, fade));
        }

        int capY = ground - stemH;
        int rx = (int) (18 + W * 0.13f * g);
        int ry = (int) (10 + H * 0.08f * g);
        disc(c, cx, capY, rx, ry, withAlpha(0xFF3A2A2A, fade));
        disc(c, cx, capY - ry / 6, (int) (rx * 0.85f), (int) (ry * 0.8f), withAlpha(0xFF9A2A10, fade));
        disc(c, cx, capY - ry / 4, (int) (rx * 0.6f), (int) (ry * 0.55f), withAlpha(0xFFFF7A18, fade));
        disc(c, cx, capY - ry / 3, (int) (rx * 0.3f), (int) (ry * 0.3f), withAlpha(0xFFFFE27A, fade));

        if (age < 600) c.fill(0, 0, W, H, withAlpha(0xFFFFFFFF, 1f - age / 600f));
    }

    // 50M-150M: the screen dims into a starfield with a giant spinning spiral galaxy
    private static void galaxy(GuiGraphicsExtractor c, int W, int H, long age) {
        long dur = 6000;
        if (age < 0 || age > dur) return;
        float a = Math.min(clamp01(age / 800f), clamp01((dur - age) / 1200f));
        c.fill(0, 0, W, H, withAlpha(0xFF05020F, 0.55f * a));

        for (int i = 0; i < 140; i++) {
            int sx = (int) (noise(i * 3 + 1) * W);
            int sy = (int) (noise(i * 3 + 2) * H);
            float tw = 0.35f + 0.65f * Math.abs(Mth.sin(age / 250f + i));
            int s = noise(i * 3 + 3) > 0.9f ? 2 : 1;
            c.fill(sx, sy, sx + s, sy + s, withAlpha(0xFFFFFFFF, tw * a));
        }

        int cx = W / 2, cy = H / 2;
        float R = Math.min(W, H) * 0.42f * easeOut(clamp01(age / 1500f));
        float rot = age / 1400f;
        for (int arm = 0; arm < 4; arm++) {
            for (int j = 0; j < 80; j++) {
                float f = j / 80f;
                float ang = arm * (float) (Math.PI / 2) + f * 5.0f + rot;
                float rad = f * R;
                float jx = (noise(arm * 100 + j) - 0.5f) * 14 * f;
                float jy = (noise(arm * 100 + j + 5000) - 0.5f) * 14 * f;
                int px = cx + (int) (Mth.cos(ang) * rad + jx);
                int py = cy + (int) (Mth.sin(ang) * rad * 0.55f + jy);
                int col = f < 0.5f ? lerp(0xFFFFE9A0, 0xFF7B5CFF, f * 2) : lerp(0xFF7B5CFF, 0xFFFF5CC8, (f - 0.5f) * 2);
                int s = f < 0.3f ? 3 : 2;
                c.fill(px, py, px + s, py + s, withAlpha(col, a));
            }
        }
        for (int k = 0; k < 6; k++) { // glowing core
            disc(c, cx, cy, 44 - k * 7, 24 - k * 4, withAlpha(0xFFFFF0B0, 0.13f * (k + 1) * a));
        }
    }

    // 150M-500M: a disco ball drops in, sweeping colored beams fill the screen
    private static void disco(GuiGraphicsExtractor c, int W, int H, long age) {
        long dur = 7000;
        if (age < 0 || age > dur) return;
        float a = Math.min(clamp01(age / 500f), clamp01((dur - age) / 1000f));
        c.fill(0, 0, W, H, withAlpha(rgb(age / 1200f), 0.10f * a));

        int bx = W / 2;
        float drop = easeOut(clamp01(age / 1100f));
        int by = (int) (-50 + (H * 0.25f + 50) * drop);
        int R = 38;

        for (int i = 0; i < 10; i++) {
            float sx = W * (0.5f + 0.46f * Mth.sin(age / 800f + i * 1.3f));
            float sy = H * (0.55f + 0.38f * Mth.sin(age / 1000f + i * 2.1f));
            int col = rgb(i / 10f + age / 3000f);
            line(c, bx, by, sx, sy, 3, withAlpha(col, 0.12f * a), 2);
            int rad = 26 + (int) (8 * Mth.sin(age / 200f + i));
            disc(c, (int) sx, (int) sy, rad, rad, withAlpha(col, 0.10f * a));
            disc(c, (int) sx, (int) sy, rad / 2, rad / 2, withAlpha(col, 0.18f * a));
        }

        c.fill(bx, 0, bx + 1, by - R, 0xFFCCCCCC);
        disc(c, bx, by, R, R, 0xFF8A8A92);
        int shift = (int) (age / 70) % 8;
        for (int gy = -R; gy < R; gy += 6) {
            for (int gx = -R; gx < R; gx += 6) {
                if ((gx + 3) * (gx + 3) + (gy + 3) * (gy + 3) > R * R) continue;
                int idx = (gx + R) / 6 + ((gy + R) / 6) * 13 + shift;
                float n = noise(idx);
                int col = n > 0.8f ? 0xFFFFFFFF
                    : n > 0.55f ? rgb(n + age / 1500f)
                    : n > 0.3f ? 0xFFC8C8D0 : 0xFF6A6A74;
                c.fill(bx + gx, by + gy, bx + gx + 5, by + gy + 5, col);
            }
        }
    }

    // 500M+: everything, back to back, with a rainbow screen frame and a giant banner
    private static void insane(GuiGraphicsExtractor c, Font font, int W, int H, long age, Bounty b) {
        long dur = 13500;
        if (age < 0 || age > dur) return;
        float a = Math.min(clamp01(age / 300f), clamp01((dur - age) / 1500f));

        c.fill(0, 0, W, H, withAlpha(rgb(age / 800f), 0.08f * a));
        int seg = 24;
        for (int x = 0; x < W; x += seg) {
            int col = withAlpha(rgb(x / (float) W + age / 700f), a);
            c.fill(x, 0, x + seg, 6, col);
            c.fill(x, H - 6, x + seg, H, col);
        }
        for (int y = 0; y < H; y += seg) {
            int col = withAlpha(rgb(y / (float) H + age / 700f), a);
            c.fill(0, y, 6, y + seg, col);
            c.fill(W - 6, y, W, y + seg, col);
        }

        // Timeline: lightning x2 -> nuke -> firework barrage -> galaxy -> disco
        lightning(c, W, H, age, b.seed(), W * 0.3f, H * 0.5f);
        lightning(c, W, H, age - 250, b.seed() + 99, W * 0.7f, H * 0.5f);
        nuke(c, W, H, age - 1200);
        fireworks(c, W, H, age - 2600, b.seed(), 8);
        galaxy(c, W, H, age - 4600);
        disco(c, W, H, age - 6500);

        if (age < 800 && (age / 60) % 2 == 0) {
            c.fill(0, 0, W, H, withAlpha(0xFFFFFFFF, 0.35f * (1 - age / 800f)));
        }

        // Shaking rainbow banner
        if (age > 300 && age < 8000) {
            float pop = easeOut(clamp01((age - 300) / 400f));
            float bannerA = clamp01((8000 - age) / 600f);
            float shx = (noise((int) (age / 30)) - 0.5f) * 6f;
            float shy = (noise((int) (age / 30) + 99) - 0.5f) * 6f;
            c.pose().pushMatrix();
            c.pose().translate(W / 2f + shx, H * 0.14f + shy);
            c.pose().scale(3f * pop, 3f * pop);
            ctext(c, font, "LEGENDARY BOUNTY", 0, 0, withAlpha(rgb(age / 200f), bannerA));
            ctext(c, font, b.target() + "  " + fmt(b.amount()), 0, 12, withAlpha(0xFFFFFFFF, bannerA));
            c.pose().popMatrix();
        }
    }

    // ------------------------------------------------------------------
    // Drawing + math helpers
    // ------------------------------------------------------------------
    private static void line(GuiGraphicsExtractor c, float x1, float y1, float x2, float y2, int thick, int color, int step) {
        float dx = x2 - x1, dy = y2 - y1;
        int steps = Math.max(1, (int) (Math.max(Math.abs(dx), Math.abs(dy)) / step));
        int h = thick / 2;
        for (int i = 0; i <= steps; i++) {
            float f = i / (float) steps;
            int px = (int) (x1 + dx * f), py = (int) (y1 + dy * f);
            c.fill(px - h, py - h, px - h + thick, py - h + thick, color);
        }
    }

    private static void disc(GuiGraphicsExtractor c, int cx, int cy, int rx, int ry, int color) {
        if (rx <= 0 || ry <= 0) return;
        for (int dy = -ry; dy <= ry; dy++) {
            double q = dy / (double) ry;
            int hw = (int) (rx * Math.sqrt(Math.max(0, 1.0 - q * q)));
            c.fill(cx - hw, cy + dy, cx + hw, cy + dy + 1, color);
        }
    }

    private static void ctext(GuiGraphicsExtractor c, Font font, String text, int cx, int y, int color) {
        c.text(font, text, cx - font.width(text) / 2, y, color, true);
    }

    private static float clamp01(float v) {
        return Math.max(0f, Math.min(1f, v));
    }

    private static float easeOut(float t) {
        t = clamp01(t);
        return 1f - (1f - t) * (1f - t) * (1f - t);
    }

    private static float noise(int n) {
        double s = Math.sin(n * 12.9898) * 43758.5453;
        return (float) (s - Math.floor(s));
    }

    private static int withAlpha(int argb, float a) {
        int al = (int) (255 * clamp01(a));
        return (al << 24) | (argb & 0xFFFFFF);
    }

    private static int rgb(float h) {
        h = h - (float) Math.floor(h);
        return 0xFF000000 | Mth.hsvToRgb(h, 0.85f, 1f);
    }

    private static int lerp(int a, int b, float t) {
        t = clamp01(t);
        int ar = (a >> 16) & 255, ag = (a >> 8) & 255, ab = a & 255;
        int br = (b >> 16) & 255, bg = (b >> 8) & 255, bb = b & 255;
        int r = (int) (ar + (br - ar) * t);
        int g = (int) (ag + (bg - ag) * t);
        int bl = (int) (ab + (bb - ab) * t);
        return 0xFF000000 | (r << 16) | (g << 8) | bl;
    }

    // "5m" -> 5_000_000, "1.5b" -> 1_500_000_000, "250000" -> 250000
    private static long parseAmount(String s) {
        s = s.toLowerCase(Locale.ROOT);
        double mult = 1;
        char last = s.charAt(s.length() - 1);
        if (last == 'k') mult = 1e3;
        else if (last == 'm') mult = 1e6;
        else if (last == 'b') mult = 1e9;
        if (mult != 1) s = s.substring(0, s.length() - 1);
        return Math.round(Double.parseDouble(s) * mult);
    }

    private static String fmt(long v) {
        if (v >= 1_000_000_000L) return "$" + trim(v / 1e9) + "B";
        if (v >= 1_000_000L) return "$" + trim(v / 1e6) + "M";
        if (v >= 1_000L) return "$" + trim(v / 1e3) + "K";
        return "$" + v;
    }

    private static String trim(double d) {
        String s = String.format(Locale.ROOT, "%.2f", d);
        if (s.contains(".")) {
            s = s.replaceAll("0+$", "");
            s = s.replaceAll("\\.$", "");
        }
        return s;
    }
}
