
package com.example.bountyhud;
 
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
    // The three rare tiers have an unreachable min, so only the rare
    // counter (every RARE_EVERY big bounties) can produce them.
    // ------------------------------------------------------------------
    enum Tier {
        NONE(0L, "WANTED", 0xFFCC2222, 0),
        CONFETTI(250_000L, "NEW BOUNTY", 0xFF6EE7B7, 2800),
        FIREWORKS(1_000_000L, "WANTED", 0xFFFF9F43, 3600),
        AURORA(5_000_000L, "NORTHERN LIGHTS", 0xFF5EEAD4, 4500),
        LIGHTNING(10_000_000L, "ELECTRIFIED", 0xFF5CB8FF, 2200),
        MATRIX(15_000_000L, "SYSTEM HACKED", 0xFF22FF66, 4500),
        NUKE(25_000_000L, "DETONATED", 0xFFFF4A1C, 5000),
        METEOR(35_000_000L, "METEOR STRIKE", 0xFFFF7A3D, 5200),
        GALAXY(50_000_000L, "COSMIC", 0xFFA66BFF, 6000),
        BLACKHOLE(90_000_000L, "SINGULARITY", 0xFF9B5CFF, 6500),
        DISCO(150_000_000L, "DISCO FEVER", 0xFFFF5CE1, 7000),
        GOLDRUSH(300_000_000L, "JACKPOT", 0xFFFFD700, 6500),
        INSANE(500_000_000L, "!! LEGENDARY !!", 0xFFFFFFFF, 13500),
        SUPERNOVA(Long.MAX_VALUE, "* RARE: SUPERNOVA *", 0xFFFFFFFF, 9000),
        GLITCH(Long.MAX_VALUE, "* RARE: BREACH *", 0xFF00FFE1, 8000),
        PHOENIX(Long.MAX_VALUE, "* RARE: PHOENIX *", 0xFFFF6A00, 9000);
 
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
 
        boolean rare() {
            return this == SUPERNOVA || this == GLITCH || this == PHOENIX;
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
 
    // ---- Rare drop settings: every RARE_EVERY-th bounty of RARE_MIN or more triggers a rare effect ----
    static final int RARE_EVERY = 10;
    static final long RARE_MIN = 10_000_000L;
    private static int bigCount = 0;
    private static int rareIdx = 0;
 
    // Layout / animation constants (user-adjustable settings live in BountyConfig)
    private static final int BOX_W = 168;
    private static final int BOX_H = 36;
    private static final int GAP = 6;
    private static final int MARGIN = 8;
    private static final long SLIDE_IN = 520;
    private static final long BOX_LIFE = 3000;   // box stays this long, then slides away
    private static final long SLIDE_OUT = 450;
    private static final long FLASH_MS = 1200;
 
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
 
            // /bountyhud preview <any tier name, including the rare ones>
            LiteralArgumentBuilder<FabricClientCommandSource> preview = literal("preview");
            for (Tier t : Tier.values()) {
                if (t == Tier.NONE) continue;
                preview.then(literal(t.name().toLowerCase(Locale.ROOT)).executes(ctx -> {
                    long amt = t.rare() ? RARE_MIN : t.min;
                    spawn("TestDummy", amt, t);
                    ctx.getSource().sendFeedback(Component.literal("Previewing " + t.name() + " (" + fmt(amt) + ")"));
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
 
            root.then(literal("status").executes(ctx -> {
                int into = bigCount % RARE_EVERY;
                ctx.getSource().sendFeedback(Component.literal("Rare progress: " + into + "/" + RARE_EVERY
                    + " (bounties of " + fmt(RARE_MIN) + "+)"));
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
        final String who = m.group(1) + " added";
        final long amount = amt;
        Minecraft.getInstance().execute(() -> addBounty(who, amount));
    }
 
    // Normal entry point: picks the tier from the amount and runs the rare counter.
    static void addBounty(String player, long amount) {
        Tier tier = tierFor(amount);
        if (amount >= RARE_MIN) {
            bigCount++;
            if (bigCount % RARE_EVERY == 0) {
                Tier[] rares = {Tier.SUPERNOVA, Tier.GLITCH, Tier.PHOENIX};
                tier = rares[rareIdx % rares.length];
                rareIdx++;
            }
        }
        spawn(player, amount, tier);
    }
 
    // Spawns a bounty with an explicit tier (used by previews and the rare system).
    static void spawn(String player, long amount, Tier tier) {
        long created = System.currentTimeMillis();
        BOUNTIES.add(new Bounty(player, amount, created, tier, created ^ ((long) player.hashCode() << 20)));
        playSpawnSound(tier);
    }
 
    private static void playSpawnSound(Tier t) {
        if (!BountyConfig.sounds) return;
        SoundEvent s = null;
        float p = 0.8f;
        switch (t) {
            case CONFETTI -> { s = SoundEvents.UI_TOAST_CHALLENGE_COMPLETE; p = 1.5f; }
            case FIREWORKS -> s = SoundEvents.FIREWORK_ROCKET_LAUNCH;
            case AURORA -> { s = SoundEvents.END_PORTAL_SPAWN; p = 1.6f; }
            case LIGHTNING -> s = SoundEvents.LIGHTNING_BOLT_THUNDER;
            case MATRIX -> { s = SoundEvents.UI_TOAST_CHALLENGE_COMPLETE; p = 0.6f; }
            case NUKE -> s = SoundEvents.WARDEN_SONIC_BOOM;
            case METEOR -> { s = SoundEvents.WARDEN_SONIC_BOOM; p = 1.4f; }
            case GALAXY -> s = SoundEvents.END_PORTAL_SPAWN;
            case BLACKHOLE -> { s = SoundEvents.END_PORTAL_SPAWN; p = 0.5f; }
            case DISCO -> s = SoundEvents.UI_TOAST_CHALLENGE_COMPLETE;
            case GOLDRUSH -> { s = SoundEvents.UI_TOAST_CHALLENGE_COMPLETE; p = 1.2f; }
            case INSANE -> s = SoundEvents.WITHER_SPAWN;
            case SUPERNOVA -> { s = SoundEvents.WITHER_SPAWN; p = 0.6f; }
            case GLITCH -> { s = SoundEvents.WARDEN_SONIC_BOOM; p = 0.5f; }
            case PHOENIX -> { s = SoundEvents.END_PORTAL_SPAWN; p = 0.7f; }
            default -> { }
        }
        if (s != null) {
            Minecraft.getInstance().getSoundManager().play(SimpleSoundInstance.forUI(s, p, 0.8f));
        }
    }
 
    // ------------------------------------------------------------------
    // Render entry
    // ------------------------------------------------------------------
    private void render(GuiGraphicsExtractor c, DeltaTracker tick) {
        Minecraft mc = Minecraft.getInstance();
        long now = System.currentTimeMillis();
        BOUNTIES.removeIf(b -> now - b.created() > Math.max(BOX_LIFE + SLIDE_OUT, b.tier().duration) + 100);
        if (BOUNTIES.isEmpty()) return;
 
        Font font = mc.font;
        int W = mc.getWindow().getGuiScaledWidth();
        int H = mc.getWindow().getGuiScaledHeight();
        float s = BountyConfig.scale;
        int Wv = Math.round(W / s);
        int Hv = Math.round(H / s);
 
        // Stack slots: a box that is sliding away smoothly gives its space back
        int n = BOUNTIES.size();
        float[] slot = new float[n];
        float acc = 0f;
        for (int i = 0; i < n; i++) {
            slot[i] = acc;
            acc += occupancy(now - BOUNTIES.get(i).created());
        }
 
        // Pass 1: screen-wide effects (behind the boxes so the boxes stay crisp)
        for (int i = 0; i < n; i++) {
            Bounty b = BOUNTIES.get(i);
            long age = now - b.created();
            Tier tier = b.tier();
            int[] pos = boxPos(slot[i], 1f, Wv, Hv);
            float bx = (pos[0] + BOX_W / 2f) * s;
            float by = (pos[1] + BOX_H / 2f) * s;
            if (age < 900) ring(c, bx, by, age, tier.rare() ? rgb(now / 300f) : tier.color);
            if (age >= tier.duration) continue;
            switch (tier) {
                case CONFETTI -> confetti(c, W, H, age, b.seed());
                case FIREWORKS -> fireworks(c, W, H, age, b.seed(), 4);
                case AURORA -> aurora(c, W, H, age);
                case LIGHTNING -> lightning(c, W, H, age, b.seed(), bx, by);
                case MATRIX -> matrix(c, font, W, H, age);
                case NUKE -> nuke(c, W, H, age);
                case METEOR -> meteors(c, W, H, age, b.seed());
                case GALAXY -> galaxy(c, W, H, age);
                case BLACKHOLE -> blackhole(c, W, H, age);
                case DISCO -> disco(c, W, H, age);
                case GOLDRUSH -> goldrush(c, font, W, H, age, b);
                case INSANE -> insane(c, font, W, H, age, b);
                case SUPERNOVA -> supernova(c, font, W, H, age, b);
                case GLITCH -> glitch(c, font, W, H, age, b);
                case PHOENIX -> phoenix(c, font, W, H, age, b);
                default -> { }
            }
        }
 
        // Pass 2: the boxes (scaled by the user's setting)
        c.pose().pushMatrix();
        c.pose().scale(s, s);
        for (int i = 0; i < n; i++) {
            drawBox(c, font, BOUNTIES.get(i), slot[i], Wv, Hv, now);
        }
        c.pose().popMatrix();
    }
 
    // ------------------------------------------------------------------
    // Box lifecycle / layout
    // ------------------------------------------------------------------
    // 0 = off-screen, 1 = settled. Slides in with a little overshoot, waits, then slides away.
    private static float boxEase(long age) {
        if (age < SLIDE_IN) return easeOutBack(age / (float) SLIDE_IN);
        if (age < BOX_LIFE) return 1f;
        return 1f - easeIn((age - BOX_LIFE) / (float) SLIDE_OUT);
    }
 
    // How much stack space the box takes (shrinks smoothly while it leaves)
    private static float occupancy(long age) {
        if (age < BOX_LIFE) return 1f;
        if (age >= BOX_LIFE + SLIDE_OUT) return 0f;
        float t = (age - BOX_LIFE) / (float) SLIDE_OUT;
        return 1f - t * t * (3f - 2f * t);
    }
 
    // Box position in "virtual" (pre-scale) coordinates.
    private static int[] boxPos(float slot, float ease, int Wv, int Hv) {
        BountyConfig.Anchor a = BountyConfig.anchor;
        int x;
        int slide = Math.round(ease * (BOX_W + MARGIN + BountyConfig.offX));
        if (a.right) x = Wv - slide;
        else x = -BOX_W + slide;
        int y;
        int step = Math.round(slot * (BOX_H + GAP));
        if (a.top) y = MARGIN + BountyConfig.offY + step;
        else y = Hv - MARGIN - BountyConfig.offY - BOX_H - step;
        return new int[] {x, y};
    }
 
    private static int accentFor(Tier tier, long now) {
        float w = 0.5f + 0.5f * Mth.sin(now / 450f);
        return switch (tier) {
            case LIGHTNING -> noise((int) (now / 60)) > 0.7f ? 0xFFFFFFFF : tier.color;
            case NUKE -> lerp(0xFFAA1100, 0xFFFFB000, 0.5f + 0.5f * Mth.sin(now / 140f));
            case GALAXY -> lerp(0xFF6B3BFF, 0xFF3BB6FF, 0.5f + 0.5f * Mth.sin(now / 500f));
            case DISCO -> rgb(now / 1200f);
            case INSANE -> rgb(now / 400f);
            case SUPERNOVA -> rgb(now / 700f);
            case AURORA -> lerp(0xFF2DD4BF, 0xFFA78BFA, w);
            case BLACKHOLE -> lerp(0xFF7C3AED, 0xFFF97316, w);
            case GOLDRUSH -> lerp(0xFFFFC400, 0xFFFFF3A0, w);
            case GLITCH -> noise((int) (now / 80)) > 0.5f ? 0xFF00FFE1 : 0xFFFF2E93;
            case PHOENIX -> lerp(0xFFFF3B00, 0xFFFFD000, w);
            default -> tier.color;
        };
    }
 
    // ------------------------------------------------------------------
    // The bounty box: dark glass card, glow, badge, countdown bar
    // ------------------------------------------------------------------
    private static void drawBox(GuiGraphicsExtractor c, Font font, Bounty b, float slot, int Wv, int Hv, long now) {
        long age = now - b.created();
        if (age >= BOX_LIFE + SLIDE_OUT) return;
        Tier tier = b.tier();
        boolean rare = tier.rare();
 
        int[] pos = boxPos(slot, boxEase(age), Wv, Hv);
        int x = pos[0];
        int y = pos[1];
        if (tier == Tier.INSANE || tier == Tier.GLITCH) {
            x += Math.round((noise((int) (now / 35)) - 0.5f) * 4);
            y += Math.round((noise((int) (now / 35) + 777) - 0.5f) * 4);
        }
 
        int accent = accentFor(tier, now);
        BountyConfig.Palette pal = BountyConfig.palette;
        boolean themed = pal != BountyConfig.Palette.TIER && tier != Tier.INSANE && !rare;
 
        int panel = withAlpha(lerp(0xFF0D0F14, accent, 0.07f), 0.93f);
        int border = withAlpha(accent, 0.9f);
        if (themed) {
            accent = pal.colorA();
            border = ((now / 450) % 2 == 0) ? pal.colorA() : pal.colorB(); // blinking "string lights" border
            panel = pal.bg;
        }
        if (age < FLASH_MS) {
            border = lerp(border, 0xFFFFFFFF, 0.5f + 0.5f * Mth.sin(age / 90f));
        }
 
        // Soft glow
        float glow = (rare ? 1.1f : 0.55f) * (0.75f + 0.25f * Mth.sin(now / 300f));
        if (age < 900) glow += 0.8f * (1f - age / 900f);
        for (int g = 5; g >= 1; g--) {
            rrect(c, x - g, y - g, BOX_W + 2 * g, BOX_H + 2 * g, 6 + g, withAlpha(accent, 0.035f * glow * (6 - g)));
        }
 
        // Border + glass panel + top sheen
        rrect(c, x - 1, y - 1, BOX_W + 2, BOX_H + 2, 6, border);
        rrect(c, x, y, BOX_W, BOX_H, 5, panel);
        gradV(c, x + 4, y + 1, BOX_W - 8, BOX_H / 2, 0x14FFFFFF, 0x00FFFFFF);
 
        // Inner animated decoration, clipped to the box
        c.enableScissor(x + 1, y + 1, x + BOX_W - 1, y + BOX_H - 1);
        switch (tier) {
            case CONFETTI, FIREWORKS -> sparkles(c, x, y, now);
            case AURORA -> miniAurora(c, x, y, now, 0xFF2DD4BF, 0xFFA78BFA);
            case LIGHTNING -> miniArc(c, x, y, now, b.seed());
            case MATRIX -> miniAurora(c, x, y, now, 0xFF22FF66, 0xFF0A8F3A);
            case NUKE -> miniStreaks(c, x, y, now, 0xFFFF7A18);
            case METEOR -> miniStreaks(c, x, y, now, 0xFFFFB347);
            case GALAXY, BLACKHOLE -> miniGalaxy(c, x, y, now);
            case DISCO -> miniDisco(c, x, y, now);
            case GOLDRUSH -> {
                miniStreaks(c, x, y, now, 0xFFFFD700);
                sparkles(c, x, y, now);
            }
            case INSANE -> {
                miniGalaxy(c, x, y, now);
                miniDisco(c, x, y, now);
                sparkles(c, x, y, now);
            }
            case SUPERNOVA -> {
                miniDisco(c, x, y, now);
                sparkles(c, x, y, now);
            }
            case GLITCH -> miniGlitch(c, x, y, now);
            case PHOENIX -> {
                miniStreaks(c, x, y, now, 0xFFFF5A1A);
                sparkles(c, x, y, now);
            }
            default -> { }
        }
        if (themed) {
            if (pal != BountyConfig.Palette.GOLDEN && pal != BountyConfig.Palette.CUSTOM) snow(c, x, y, now);
            if (pal == BountyConfig.Palette.CHRISTMAS) lights(c, x, y, now);
        }
        c.disableScissor();
 
        // Badge (left)
        int badgeInner = withAlpha(lerp(0xFF0D0F14, accent, 0.20f), 1f);
        rrect(c, x + 6, y + 6, 24, 24, 6, withAlpha(accent, 0.55f));
        rrect(c, x + 7, y + 7, 22, 22, 5, badgeInner);
        String glyph = rare ? "\u2605" : "$";
        float gs = 1.5f;
        float gx = x + 6 + 12 - (font.width(glyph) * gs) / 2f;
        float gy = y + 6 + 12 - (8 * gs) / 2f;
        c.pose().pushMatrix();
        c.pose().translate(gx, gy);
        c.pose().scale(gs, gs);
        c.text(font, glyph, 0, 0, accent, true);
        c.pose().popMatrix();
 
        // Label (small, accent)
        int labelColor = themed ? pal.labelColor() : accent;
        c.pose().pushMatrix();
        c.pose().translate(x + 36, y + 7);
        c.pose().scale(0.75f, 0.75f);
        c.text(font, tier.label, 0, 0, labelColor, true);
        c.pose().popMatrix();
 
        // Amount (right, slightly larger)
        String money = fmt(b.amount());
        int moneyColor = tier == Tier.INSANE ? rgb(now / 250f + 0.5f)
            : themed ? pal.moneyColor() : (rare ? accent : 0xFFFFD84A);
        float ms = 1.25f;
        float mw = font.width(money) * ms;
        c.pose().pushMatrix();
        c.pose().translate(x + BOX_W - 8 - mw, y + 15);
        c.pose().scale(ms, ms);
        c.text(font, money, 0, 0, moneyColor, true);
        c.pose().popMatrix();
 
        // Name (trimmed to fit)
        String name = b.target();
        int maxW = BOX_W - 36 - (int) mw - 16;
        while (name.length() > 3 && font.width(name) > maxW) name = name.substring(0, name.length() - 1);
        c.text(font, name, x + 36, y + 18, 0xFFFFFFFF, true);
 
        // Countdown bar
        int barW = BOX_W - 12;
        rrect(c, x + 6, y + BOX_H - 5, barW, 2, 1, 0x14FFFFFF);
        float remain = clamp01(1f - age / (float) BOX_LIFE);
        int fw = (int) (barW * remain);
        if (fw > 1) gradH(c, x + 6, y + BOX_H - 5, fw, 2, accent, mix(accent, 0xFFFFFFFF, 0.55f));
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
 
    // Slow waving colour bands (aurora / matrix)
    private static void miniAurora(GuiGraphicsExtractor c, int x, int y, long now, int colA, int colB) {
        for (int px = 0; px < BOX_W; px += 3) {
            float w = 0.5f + 0.5f * Mth.sin(px / 22f + now / 450f);
            int top = y + 4 + (int) (6 * w);
            int bot = top + 10 + (int) (8 * (1f - w));
            c.fill(x + px, top, x + px + 3, bot, withAlpha(lerp(colA, colB, px / (float) BOX_W), 0.20f));
        }
    }
 
    // Diagonal light streaks sweeping across
    private static void miniStreaks(GuiGraphicsExtractor c, int x, int y, long now, int color) {
        for (int k = 0; k < 3; k++) {
            int px = x + (int) ((now / 14 + k * 61) % (BOX_W + 50)) - 10;
            for (int row = 0; row < BOX_H; row += 2) {
                c.fill(px - row / 2, y + row, px - row / 2 + 6, y + row + 2, withAlpha(color, 0.16f));
            }
        }
    }
 
    private static void miniGlitch(GuiGraphicsExtractor c, int x, int y, long now) {
        int slot = (int) (now / 110);
        for (int k = 0; k < 3; k++) {
            float n = noise(slot * 5 + k);
            int sy = y + (int) (n * (BOX_H - 3));
            int off = (int) ((noise(slot * 3 + k * 11) - 0.5f) * 60);
            c.fill(x + Math.max(0, off), sy, x + BOX_W + Math.min(0, off), sy + 2,
                withAlpha(k % 2 == 0 ? 0xFF00FFE1 : 0xFFFF2E93, 0.30f));
        }
        for (int row = 0; row < BOX_H; row += 4) c.fill(x, y + row, x + BOX_W, y + row + 1, 0x22000000);
    }
 
    // ------------------------------------------------------------------
    // Screen-wide effects. Each takes `age` in ms since the effect started.
    // ------------------------------------------------------------------
 
    // Expanding pulse ring from the box on spawn (all tiers)
    private static void ring(GuiGraphicsExtractor c, float cx, float cy, long age, int color) {
        float t = clamp01(age / 900f);
        float r = easeOut(t) * 120f;
        float a = 1f - t;
        for (int k = 0; k < 48; k++) {
            float ang = k / 48f * 6.2832f;
            int px = (int) (cx + Mth.cos(ang) * r);
            int py = (int) (cy + Mth.sin(ang) * r);
            c.fill(px, py, px + 2, py + 2, withAlpha(color, 0.7f * a));
        }
    }
 
    // 250K-1M: colourful confetti rains down
    private static void confetti(GuiGraphicsExtractor c, int W, int H, long age, long seed) {
        if (age < 0 || age > 2800) return;
        int sd = (int) (seed % 997);
        for (int i = 0; i < 110; i++) {
            float delay = noise(i * 5 + sd) * 500f;
            float t = age - delay;
            if (t < 0 || t > 2200) continue;
            float x = W * noise(i * 5 + 1 + sd) + Mth.sin(t / 230f + i) * 12f;
            float y = -10 + t * (0.15f + noise(i * 5 + 2 + sd) * 0.2f);
            float a = clamp01((2200 - t) / 500f);
            int w = 1 + (int) (3 * Math.abs(Mth.sin(t / 110f + i)));
            int col = withAlpha(rgb(noise(i * 5 + 3 + sd)), a);
            c.fill((int) x, (int) y, (int) x + w + 1, (int) y + 3, col);
        }
    }
 
    // 1M-5M: rockets launch from the bottom and burst into falling sparks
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
 
    // 5M-10M: northern lights ribbons wave across the top of the screen
    private static void aurora(GuiGraphicsExtractor c, int W, int H, long age) {
        long dur = 4500;
        if (age < 0 || age > dur) return;
        float a = Math.min(clamp01(age / 700f), clamp01((dur - age) / 1000f));
        c.fill(0, 0, W, H, withAlpha(0xFF020812, 0.35f * a));
        for (int i = 0; i < 70; i++) {
            int sx = (int) (noise(i * 3 + 500) * W);
            int sy = (int) (noise(i * 3 + 501) * H * 0.6f);
            float tw = 0.3f + 0.7f * Math.abs(Mth.sin(age / 300f + i));
            c.fill(sx, sy, sx + 1, sy + 1, withAlpha(0xFFFFFFFF, tw * a));
        }
        for (int layer = 0; layer < 3; layer++) {
            int col = layer == 0 ? 0xFF34D399 : layer == 1 ? 0xFF22D3EE : 0xFFA78BFA;
            for (int x = 0; x < W; x += 3) {
                float wave = Mth.sin(x / 80f + age / 650f + layer * 1.9f) + 0.5f * Mth.sin(x / 31f - age / 420f + layer);
                int yc = (int) (H * (0.20f + layer * 0.07f) + wave * 18f);
                int hh = (int) (34 + 16 * Mth.sin(x / 55f + age / 500f + layer * 2f));
                c.fill(x, yc - hh, x + 3, yc + hh / 3, withAlpha(col, 0.06f * a));
                c.fill(x, yc - hh / 2, x + 3, yc + hh / 4, withAlpha(col, 0.10f * a));
                c.fill(x, yc, x + 3, yc + 2, withAlpha(0xFFFFFFFF, 0.22f * a));
            }
        }
    }
 
    // 10M-15M: screen flashes and jagged bolts strike the bounty box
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
 
    // 15M-25M: green digital rain
    private static final String[] GLYPHS = "01$#@ABCDEFXYZ%&".split("");
 
    private static void matrix(GuiGraphicsExtractor c, Font font, int W, int H, long age) {
        long dur = 4500;
        if (age < 0 || age > dur) return;
        float a = Math.min(clamp01(age / 500f), clamp01((dur - age) / 900f));
        if (a < 0.03f) return;
        c.fill(0, 0, W, H, withAlpha(0xFF001408, 0.45f * a));
        for (int col = 0; col < W; col += 14) {
            int ci = col / 14;
            float speed = 90f + noise(ci * 3) * 170f;
            int len = 7 + (int) (noise(ci * 3 + 1) * 8);
            float head = (age * speed / 1000f + noise(ci * 3 + 2) * H) % (H + len * 10);
            for (int k = 0; k < len; k++) {
                int y = (int) head - k * 10;
                if (y < -10 || y > H) continue;
                int gi = (int) (noise(ci * 131 + k * 17 + (int) (age / 110)) * GLYPHS.length) % GLYPHS.length;
                int color = k == 0 ? 0xFFEFFFEF : lerp(0xFF22FF66, 0xFF063A1A, k / (float) len);
                c.text(font, GLYPHS[gi], col, y, withAlpha(color, a * (1f - k / (float) len)), false);
            }
        }
    }
 
    // 25M-35M: white-out, shockwave, and a growing mushroom cloud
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
 
    // 35M-50M: a meteor shower streaks across the sky and slams into the ground
    private static void meteors(GuiGraphicsExtractor c, int W, int H, long age, long seed) {
        long dur = 5200;
        if (age < 0 || age > dur) return;
        int sd = (int) (seed % 991);
        float a = clamp01((dur - age) / 800f);
        c.fill(0, 0, W, H, withAlpha(0xFF1A0A05, 0.25f * a));
        for (int i = 0; i < 16; i++) {
            long t = age - i * 220L;
            if (t < 0) continue;
            float p = t / 1000f;
            float sx = W * (0.25f + noise(i * 7 + sd));
            float sy = -30f;
            float ex = sx - W * 0.35f;
            float ey = H * (0.55f + noise(i * 7 + 1 + sd) * 0.4f);
            if (p < 1f) {
                for (int j = 0; j < 14; j++) {
                    float q = p - j * 0.018f;
                    if (q < 0) break;
                    float px = sx + (ex - sx) * q;
                    float py = sy + (ey - sy) * q;
                    int size = Math.max(1, 5 - j / 3);
                    int col = lerp(0xFFFFF3C0, 0xFFFF4A1C, j / 14f);
                    c.fill((int) px, (int) py, (int) px + size, (int) py + size, withAlpha(col, (1f - j / 14f) * a));
                    if (j == 0) disc(c, (int) px, (int) py, 7, 7, withAlpha(0xFFFFB347, 0.35f * a));
                }
            } else {
                long it = t - 1000;
                if (it < 700) {
                    float f = it / 700f;
                    float rr = f * 70f;
                    for (int k = 0; k < 28; k++) {
                        float ang = k / 28f * 6.2832f;
                        int px = (int) (ex + Mth.cos(ang) * rr);
                        int py = (int) (ey + Mth.sin(ang) * rr * 0.5f);
                        c.fill(px, py, px + 2, py + 2, withAlpha(0xFFFFB347, (1f - f) * a));
                    }
                    disc(c, (int) ex, (int) ey, (int) (16 * (1f - f)), (int) (10 * (1f - f)), withAlpha(0xFFFFFFFF, (1f - f) * a));
                }
            }
        }
    }
 
    // 50M-90M: the screen dims into a starfield with a giant spinning spiral galaxy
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
 
    // 90M-150M: matter spirals into a black hole with a glowing accretion ring
    private static void blackhole(GuiGraphicsExtractor c, int W, int H, long age) {
        long dur = 6500;
        if (age < 0 || age > dur) return;
        float a = Math.min(clamp01(age / 900f), clamp01((dur - age) / 1200f));
        c.fill(0, 0, W, H, withAlpha(0xFF000000, 0.62f * a));
        int cx = W / 2, cy = H / 2;
        float base = Math.min(W, H);
        for (int i = 0; i < 200; i++) {
            float life = 1800f + noise(i * 4) * 2200f;
            float f = (age / life + noise(i * 4 + 1)) % 1f;
            float r0 = (0.18f + noise(i * 4 + 2) * 0.6f) * base;
            float r = r0 * (1f - f * f) + 14f;
            float ang = noise(i * 4 + 3) * 6.2832f + f * 7f + age / 700f;
            int px = cx + (int) (Mth.cos(ang) * r);
            int py = cy + (int) (Mth.sin(ang) * r * 0.42f);
            int col = f < 0.5f ? lerp(0xFF7C8CFF, 0xFFFF8A3D, f * 2) : lerp(0xFFFF8A3D, 0xFFFFF2C0, (f - 0.5f) * 2);
            int s = f > 0.7f ? 3 : 2;
            c.fill(px, py, px + s, py + s, withAlpha(col, a * (0.3f + 0.7f * f)));
        }
        float grow = easeOut(clamp01(age / 1200f));
        for (int k = 0; k < 90; k++) {
            float ang = k / 90f * 6.2832f + age / 500f;
            int px = cx + (int) (Mth.cos(ang) * 38f * grow * 1.6f);
            int py = cy + (int) (Mth.sin(ang) * 38f * grow * 0.55f);
            c.fill(px, py, px + 2, py + 2, withAlpha(rgb(k / 90f + age / 1500f), 0.85f * a));
        }
        disc(c, cx, cy, (int) (22 * grow), (int) (14 * grow), withAlpha(0xFF000000, a));
        for (int k = 0; k < 60; k++) {
            float ang = k / 60f * 6.2832f;
            int px = cx + (int) (Mth.cos(ang) * 24f * grow);
            int py = cy + (int) (Mth.sin(ang) * 15f * grow);
            c.fill(px, py, px + 1, py + 1, withAlpha(0xFFFFFFFF, 0.6f * a));
        }
    }
 
    // 150M-300M: a disco ball drops in, sweeping colored beams fill the screen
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
 
    // 300M-500M: spinning gold coins pour from the sky
    private static void goldrush(GuiGraphicsExtractor c, Font font, int W, int H, long age, Bounty b) {
        long dur = 6500;
        if (age < 0 || age > dur) return;
        float a = Math.min(clamp01(age / 500f), clamp01((dur - age) / 900f));
        c.fill(0, 0, W, H, withAlpha(0xFF2A1A00, 0.28f * a));
        for (int i = 0; i < 80; i++) {
            float t = age - noise(i * 3 + 41) * 2600f;
            if (t < 0) continue;
            float y = -12 + t * (0.12f + noise(i * 3 + 42) * 0.18f);
            if (y > H + 12) continue;
            float x = W * noise(i * 3 + 43) + Mth.sin(t / 300f + i) * 8f;
            float spin = Math.abs(Mth.cos(t / 140f + i));
            int rx = Math.max(1, (int) (5 * spin));
            disc(c, (int) x, (int) y, rx + 1, 6, withAlpha(0xFFB8860B, a));
            disc(c, (int) x, (int) y, rx, 5, withAlpha(0xFFFFD700, a));
            if (spin > 0.7f) c.fill((int) x - 1, (int) y - 3, (int) x, (int) y + 1, withAlpha(0xFFFFFFFF, a * 0.8f));
        }
        bannerText(c, font, W, H, age, 500, 4500, "JACKPOT", 0xFFFFD700, b.target() + "  " + fmt(b.amount()));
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
    // RARE effects (every RARE_EVERY-th bounty of RARE_MIN or more)
    // ------------------------------------------------------------------
 
    // Stars implode, white flash, then rainbow shockwaves and rays blast outward
    private static void supernova(GuiGraphicsExtractor c, Font font, int W, int H, long age, Bounty b) {
        long dur = 9000;
        if (age < 0 || age > dur) return;
        int cx = W / 2, cy = H / 2;
        float big = Math.max(W, H);
        float a = clamp01((dur - age) / 1500f);
        if (age < 1500) {
            float f = age / 1500f;
            c.fill(0, 0, W, H, withAlpha(0xFF000000, 0.6f * f));
            for (int i = 0; i < 120; i++) {
                float ang = noise(i * 3) * 6.2832f;
                float r0 = (0.3f + noise(i * 3 + 1) * 0.7f) * big * 0.6f;
                float r = r0 * (1f - easeIn(f));
                int px = cx + (int) (Mth.cos(ang) * r);
                int py = cy + (int) (Mth.sin(ang) * r * 0.6f);
                c.fill(px, py, px + 2, py + 2, withAlpha(0xFFFFFFFF, f));
            }
            disc(c, cx, cy, (int) (4 + 20 * f), (int) (4 + 20 * f), withAlpha(0xFFFFF4C2, f));
        } else {
            long t = age - 1500;
            c.fill(0, 0, W, H, withAlpha(0xFF000000, 0.45f * a));
            if (t < 500) c.fill(0, 0, W, H, withAlpha(0xFFFFFFFF, 1f - t / 500f));
            for (int k = 0; k < 4; k++) {
                long rt = t - k * 350L;
                if (rt < 0 || rt > 3200) continue;
                float r = easeOut(rt / 3200f) * big * 0.75f;
                float ra = (1f - rt / 3200f) * a;
                for (int d = 0; d < 360; d += 2) {
                    float ang = (float) Math.toRadians(d);
                    int px = cx + (int) (Mth.cos(ang) * r);
                    int py = cy + (int) (Mth.sin(ang) * r * 0.75f);
                    c.fill(px, py, px + 3, py + 3, withAlpha(rgb(k * 0.2f + d / 360f), ra));
                }
            }
            float len = easeOut(clamp01(t / 1800f)) * big * 0.6f;
            for (int i = 0; i < 28; i++) {
                float ang = i / 28f * 6.2832f + age / 2500f;
                line(c, cx, cy, cx + Mth.cos(ang) * len, cy + Mth.sin(ang) * len, 2,
                    withAlpha(rgb(i / 28f + age / 1500f), 0.35f * a), 3);
            }
            for (int k = 0; k < 6; k++) {
                int rr = (int) (10 * (k + 1) * (1f + easeOut(clamp01(t / 1500f))));
                disc(c, cx, cy, rr, rr, withAlpha(0xFFFFF4C2, 0.10f * (6 - k) * a));
            }
        }
        bannerText(c, font, W, H, age, 1700, 8000, "SUPERNOVA", rgb(age / 200f), b.target() + "  " + fmt(b.amount()));
    }
 
    // Scanlines, RGB-split slices, red alert border and matrix rain
    private static void glitch(GuiGraphicsExtractor c, Font font, int W, int H, long age, Bounty b) {
        long dur = 8000;
        if (age < 0 || age > dur) return;
        float a = Math.min(clamp01(age / 300f), clamp01((dur - age) / 1200f));
        c.fill(0, 0, W, H, withAlpha(0xFF00110F, 0.30f * a));
        for (int y = 0; y < H; y += 4) c.fill(0, y, W, y + 1, withAlpha(0xFF000000, 0.25f * a));
        int slot = (int) (age / 90);
        for (int i = 0; i < 10; i++) {
            if (noise(slot * 13 + i) < 0.45f) continue;
            int sy = (int) (noise(slot * 7 + i * 3) * H);
            int sh = 4 + (int) (noise(slot * 5 + i * 11) * 26);
            int off = (int) ((noise(slot * 3 + i * 17) - 0.5f) * 80);
            c.fill(Math.max(0, off), sy, Math.min(W, W + off), sy + sh,
                withAlpha(i % 2 == 0 ? 0xFF00FFE1 : 0xFFFF2E93, 0.28f * a));
        }
        for (int i = 0; i < 14; i++) {
            if (noise(slot * 19 + i) < 0.5f) continue;
            int bx = (int) (noise(slot * 23 + i * 3) * W);
            int by = (int) (noise(slot * 29 + i * 5) * H);
            c.fill(bx, by, bx + 6 + (int) (noise(i + slot) * 30), by + 3 + (int) (noise(i * 2 + slot) * 8),
                withAlpha(0xFFFFFFFF, 0.2f * a));
        }
        float pulse = 0.5f + 0.5f * Mth.sin(age / 120f);
        int edge = withAlpha(0xFFFF2E4D, (0.35f + 0.4f * pulse) * a);
        c.fill(0, 0, W, 4, edge);
        c.fill(0, H - 4, W, H, edge);
        c.fill(0, 0, 4, H, edge);
        c.fill(W - 4, 0, W, H, edge);
 
        matrix(c, font, W, H, age - 1000);
 
        if (age > 400 && age < 6500 && noise((int) (age / 70)) < 0.92f) {
            float fade = clamp01((6500 - age) / 600f);
            if (fade > 0.02f) {
                c.pose().pushMatrix();
                c.pose().translate(W / 2f, H * 0.14f);
                c.pose().scale(3f, 3f);
                ctext(c, font, "SYSTEM BREACH", -1, 0, withAlpha(0xFFFF2E93, fade * 0.8f));
                ctext(c, font, "SYSTEM BREACH", 1, 0, withAlpha(0xFF00FFE1, fade * 0.8f));
                ctext(c, font, "SYSTEM BREACH", 0, 0, withAlpha(0xFFFFFFFF, fade));
                ctext(c, font, b.target() + "  " + fmt(b.amount()), 0, 12, withAlpha(0xFFFFFFFF, fade));
                c.pose().popMatrix();
            }
        }
    }
 
    // A fiery phoenix with flapping wings rises through a storm of embers
    private static void phoenix(GuiGraphicsExtractor c, Font font, int W, int H, long age, Bounty b) {
        long dur = 9000;
        if (age < 0 || age > dur) return;
        float a = Math.min(clamp01(age / 600f), clamp01((dur - age) / 1500f));
        c.fill(0, 0, W, H, withAlpha(0xFF200500, 0.35f * a));
        for (int i = 0; i < 240; i++) {
            float life = 1700f + noise(i * 4) * 1800f;
            float f = (age / life + noise(i * 4 + 1)) % 1f;
            float x = W * noise(i * 4 + 2) + Mth.sin(age / 400f + i) * 10f * f;
            float y = H - f * H * (0.45f + 0.55f * noise(i * 4 + 3));
            int col = f < 0.4f ? lerp(0xFFFFE066, 0xFFFF7A00, f / 0.4f) : lerp(0xFFFF7A00, 0xFFB01800, (f - 0.4f) / 0.6f);
            int size = (int) (4 * (1f - f)) + 1;
            c.fill((int) x, (int) y, (int) x + size, (int) y + size, withAlpha(col, (1f - f) * a));
        }
        float rise = easeOut(clamp01(age / 2000f));
        float sc = Math.min(W, H) / 270f;
        int cx = W / 2;
        int cy = (int) (H * (0.95f - 0.28f * rise));
        float flap = 0.85f + 0.15f * Mth.sin(age / 260f);
        for (int side = -1; side <= 1; side += 2) {
            for (int k = 0; k < 10; k++) {
                float ang = (float) (-Math.PI / 2) + side * (0.25f + k * 0.17f) * flap;
                float len = (90 + k * 14) * sc * rise;
                float ex = cx + side * 8 + Mth.cos(ang) * len;
                float ey = cy + Mth.sin(ang) * len;
                int col = lerp(0xFFFFD34D, 0xFFFF4A1C, k / 10f);
                line(c, cx + side * 8, cy, ex, ey, 3, withAlpha(col, 0.55f * a), 3);
                disc(c, (int) ex, (int) ey, 4, 4, withAlpha(col, 0.5f * a));
            }
        }
        for (int k = 0; k < 5; k++) {
            int rr = (int) ((18 + k * 10) * sc * Math.max(0.2f, rise));
            disc(c, cx, cy, rr, rr, withAlpha(0xFFFFB347, 0.10f * (5 - k) * a));
        }
        bannerText(c, font, W, H, age, 700, 7500, "PHOENIX RISING", 0xFFFFA24D, b.target() + "  " + fmt(b.amount()));
    }
 
    // Big pop-in banner used by several effects
    private static void bannerText(GuiGraphicsExtractor c, Font font, int W, int H, long age, long start, long end,
                                   String title, int titleColor, String sub) {
        if (age < start || age > end) return;
        float pop = Math.max(0.01f, easeOut(clamp01((age - start) / 400f)));
        float fade = clamp01((end - age) / 600f);
        if (fade < 0.02f) return;
        c.pose().pushMatrix();
        c.pose().translate(W / 2f, H * 0.14f);
        c.pose().scale(3f * pop, 3f * pop);
        ctext(c, font, title, 0, 0, withAlpha(titleColor, fade));
        ctext(c, font, sub, 0, 12, withAlpha(0xFFFFFFFF, fade));
        c.pose().popMatrix();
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
 
    // Rounded rectangle built from row fills
    private static int cornerInset(int r, int edgeRow) {
        if (edgeRow >= r) return 0;
        double dy = r - edgeRow - 0.5;
        return r - (int) Math.round(Math.sqrt(Math.max(0, r * r - dy * dy)));
    }
 
    private static void rrect(GuiGraphicsExtractor c, int x, int y, int w, int h, int r, int color) {
        if (w <= 0 || h <= 0) return;
        r = Math.max(0, Math.min(r, Math.min(w, h) / 2));
        for (int row = 0; row < h; row++) {
            int edge = Math.min(row, h - 1 - row);
            int ins = cornerInset(r, edge);
            c.fill(x + ins, y + row, x + w - ins, y + row + 1, color);
        }
    }
 
    private static void gradH(GuiGraphicsExtractor c, int x, int y, int w, int h, int a, int b) {
        for (int i = 0; i < w; i += 2) {
            c.fill(x + i, y, Math.min(x + i + 2, x + w), y + h, mix(a, b, i / (float) Math.max(1, w)));
        }
    }
 
    private static void gradV(GuiGraphicsExtractor c, int x, int y, int w, int h, int a, int b) {
        for (int i = 0; i < h; i++) {
            c.fill(x, y + i, x + w, y + i + 1, mix(a, b, i / (float) Math.max(1, h)));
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
 
    private static float easeIn(float t) {
        t = clamp01(t);
        return t * t * t;
    }
 
    // Slight overshoot, then settles
    private static float easeOutBack(float t) {
        t = clamp01(t);
        float u = t - 1f;
        return 1f + 2.70158f * u * u * u + 1.70158f * u * u;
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
 
    // Like lerp but also blends the alpha channel
    private static int mix(int a, int b, float t) {
        t = clamp01(t);
        int aa = a >>> 24, ar = (a >> 16) & 255, ag = (a >> 8) & 255, ab = a & 255;
        int ba = b >>> 24, br = (b >> 16) & 255, bg = (b >> 8) & 255, bb = b & 255;
        int oa = (int) (aa + (ba - aa) * t);
        int or = (int) (ar + (br - ar) * t);
        int og = (int) (ag + (bg - ag) * t);
        int ob = (int) (ab + (bb - ab) * t);
        return (oa << 24) | (or << 16) | (og << 8) | ob;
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
 
