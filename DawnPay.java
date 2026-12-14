package de.dawnpay;

import com.google.gson.*;
import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.world.scores.*;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.nio.file.*;
import java.time.LocalDate;
import java.util.*;
import java.util.regex.*;

public class DawnPay implements ClientModInitializer {
    // ===== Einstellungen =====
    static long minAnim = 100_000_000L;   // ab hier Santa-Animation (per /dawnpay min <Betrag> oder im Menü änderbar)
    static final long ANIM_MS = 7000;
    static final Pattern PAY = Pattern.compile("(?i)(\\S{1,24})\\s+(?:paid|payed|sent)\\s+you\\s+\\$?\\s*([\\d.,]+\\s?[KMBT]?)");
    static final Pattern MONEY = Pattern.compile("(?i)money\\D{0,6}([\\d.,]+\\s?[KMBT]?)");
    static final Pattern NUM_LINE = Pattern.compile("(?i)^[^\\p{L}\\d]*(\\d[\\d.,]*\\s?[KMBT]?)\\s*$");
    static final long[] PRESETS = {1L, 100_000L, 1_000_000L, 10_000_000L, 100_000_000L, 1_000_000_000L};

    static final Path FILE = FabricLoader.getInstance().getConfigDir().resolve("dawnpay.json");

    // ===== Zustand =====
    static long baseline = -1, current = -1;
    static String baselineDate = "";
    static int winstreak = 0, bestStreak = 0;

    record Toast(String text, long start) {}
    static final List<Toast> toasts = new ArrayList<>();
    static String animName = null; static long animStart = 0, animAmount = 0;
    static KeyMapping ahKey, menuKey;
    static String lastMsg = ""; static long lastMsgTime = 0;

    // Auktion
    static boolean aucActive = false, aucDone = false;
    static String aucItem = "";
    static long aucEnd = 0, aucDoneAt = 0, aucWinAmount = 0;
    static String aucWinner = null;
    static final Map<String, Long> bids = new LinkedHashMap<>();

    @Override public void onInitializeClient() {
        load();
        KeyMapping.Category cat = KeyMapping.Category.register(Identifier.fromNamespaceAndPath("dawnpay", "main"));
        ahKey = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.dawnpay.ah", InputConstants.Type.KEYSYM, 75 /* K */, cat));
        menuKey = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.dawnpay.menu", InputConstants.Type.KEYSYM, 77 /* M */, cat));

        ClientReceiveMessageEvents.GAME.register((msg, overlay) -> {
            String text = msg.getString();
            Matcher m = PAY.matcher(text);
            if (!m.find()) return;
            long now = System.currentTimeMillis();
            if (text.equals(lastMsg) && now - lastMsgTime < 1500) return;   // Doppelte (z.B. Actionbar) ignorieren
            lastMsg = text; lastMsgTime = now;
            onPay(m.group(1), parse(m.group(2)));
        });

        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            if (mc.level != null && mc.player != null && mc.player.tickCount % 20 == 0) readScoreboard(mc);
            if (aucActive && System.currentTimeMillis() >= aucEnd) finishAuction();
            while (ahKey.consumeClick()) if (mc.player != null) mc.player.connection.sendCommand("ah");
            while (menuKey.consumeClick()) if (mc.player != null && mc.gui.screen() == null) mc.gui.setScreen(new MenuScreen());
        });

        ClientCommandRegistrationCallback.EVENT.register((dispatcher, ctx) -> {
            dispatcher.register(ClientCommands.literal("dawnpay")
                .then(ClientCommands.literal("test")
                    .then(ClientCommands.argument("name", StringArgumentType.word())
                        .executes(c -> { onPay(StringArgumentType.getString(c, "name"), Math.max(150_000_000L, minAnim)); return 1; })))
                .then(ClientCommands.literal("menu")
                    .executes(c -> { Minecraft.getInstance().execute(() -> Minecraft.getInstance().gui.setScreen(new MenuScreen())); return 1; }))
                .then(ClientCommands.literal("min")
                    .executes(c -> fb(c, "Animation ab " + fmt(minAnim)))
                    .then(ClientCommands.argument("betrag", StringArgumentType.word())
                        .executes(c -> {
                            long v = parse(StringArgumentType.getString(c, "betrag"));
                            if (v <= 0) return fb(c, "Ungültiger Betrag. Beispiel: /dawnpay min 10M");
                            minAnim = v; save();
                            return fb(c, "Animation jetzt ab " + fmt(v));
                        })))
                .then(ClientCommands.literal("auction")
                    .then(ClientCommands.literal("start")
                        .then(ClientCommands.argument("minuten", IntegerArgumentType.integer(1, 180))
                            .executes(c -> {
                                boolean ok = startAuction(IntegerArgumentType.getInteger(c, "minuten"));
                                return fb(c, ok ? "Auktion gestartet für: " + aucItem : "Nimm das Item für die Auktion in die Hand!");
                            })))
                    .then(ClientCommands.literal("stop").executes(c -> { if (aucActive) finishAuction(); return fb(c, "Auktion beendet."); }))
                    .then(ClientCommands.literal("clear").executes(c -> { aucDone = false; aucActive = false; return fb(c, "Auktionsanzeige gelöscht."); }))));

            dispatcher.register(ClientCommands.literal("winstreak")
                .executes(c -> {
                    winstreak++; bestStreak = Math.max(bestStreak, winstreak); save();
                    return fb(c, "Winstreak: " + winstreak + " (Rekord: " + bestStreak + ")");
                })
                .then(ClientCommands.literal("destroy").executes(c -> {
                    int old = winstreak; winstreak = 0; save();
                    return fb(c, "Winstreak zerstört. Sie war bei " + old + ".");
                })));
        });

        HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("dawnpay", "hud"), (g, delta) -> render(g));
    }

    static int fb(CommandContext<FabricClientCommandSource> c, String t) { c.getSource().sendFeedback(Component.literal(t)); return 1; }
    static void info(String t) { toasts.add(new Toast(t, System.currentTimeMillis())); }

    // ===== Zahlungen =====
    static void onPay(String from, long amount) {
        info("+" + fmt(amount) + " von " + from);
        Minecraft mc = Minecraft.getInstance();
        mc.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.EXPERIENCE_ORB_PICKUP, 1.2f));
        if (aucActive) bids.merge(from, amount, Long::sum);
        if (amount >= minAnim) {
            animName = from; animAmount = amount; animStart = System.currentTimeMillis();
            mc.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.PLAYER_LEVELUP, 1f));
        }
    }

    // ===== Auktion =====
    static boolean startAuction(int minutes) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) return false;
        var stack = mc.player.getMainHandItem();
        if (stack.isEmpty()) { info("Nimm das Item für die Auktion in die Hand!"); return false; }
        aucItem = stack.getHoverName().getString() + (stack.getCount() > 1 ? " x" + stack.getCount() : "");
        bids.clear(); aucActive = true; aucDone = false; aucWinner = null; aucWinAmount = 0;
        aucEnd = System.currentTimeMillis() + minutes * 60_000L;
        info("Auktion gestartet: " + aucItem + " (" + minutes + " Min)");
        return true;
    }

    static void finishAuction() {
        aucActive = false; aucDone = true; aucDoneAt = System.currentTimeMillis();
        aucWinner = null; aucWinAmount = 0;
        for (var e : bids.entrySet()) if (e.getValue() > aucWinAmount) { aucWinner = e.getKey(); aucWinAmount = e.getValue(); }
        Minecraft mc = Minecraft.getInstance();
        mc.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.PLAYER_LEVELUP, 1f));
        info(aucWinner == null ? "Auktion vorbei: kein Gebot" : "Auktion vorbei: " + aucWinner + " gewinnt mit " + fmt(aucWinAmount));
    }

    // ===== Kontostand aus der Scoreboard-Seitenleiste lesen =====
    static void readScoreboard(Minecraft mc) {
        Scoreboard sb = mc.level.getScoreboard();
        Objective obj = sb.getDisplayObjective(DisplaySlot.SIDEBAR);
        if (obj == null) return;
        List<PlayerScoreEntry> list = new ArrayList<>(sb.listPlayerScores(obj));
        list.sort(Comparator.comparingInt(PlayerScoreEntry::value).reversed());   // oberste Zeile zuerst
        long found = -1;
        for (PlayerScoreEntry e : list) {
            PlayerTeam team = sb.getPlayersTeam(e.owner());
            String line = PlayerTeam.formatNameForTeam(team, e.ownerName()).getString().trim();
            Matcher m = MONEY.matcher(line);
            if (m.find()) { found = parse(m.group(1)); break; }
            m = NUM_LINE.matcher(line);
            if (m.find()) {
                long v = parse(m.group(1));
                if (line.contains("$")) { found = v; break; }
                if (found < 0) found = v;
            }
        }
        if (found < 0) return;
        current = found;
        String today = LocalDate.now().toString();
        if (baseline < 0 || !today.equals(baselineDate)) { baseline = current; baselineDate = today; save(); }
    }

    // ===== Menü =====
    static class MenuScreen extends Screen {
        MenuScreen() { super(Component.literal("DawnPay")); }

        @Override protected void init() {
            int w = 220, x = this.width / 2 - w / 2, y = this.height / 2 - 80;
            addRenderableWidget(Button.builder(Component.literal("Auktion starten: 5 Min (Item in Hand)"),
                b -> { startAuction(5); onClose(); }).bounds(x, y, w, 20).build());
            addRenderableWidget(Button.builder(Component.literal("Auktion starten: 10 Min (Item in Hand)"),
                b -> { startAuction(10); onClose(); }).bounds(x, y + 24, w, 20).build());
            addRenderableWidget(Button.builder(Component.literal("Auktion beenden / Anzeige löschen"),
                b -> { if (aucActive) finishAuction(); else { aucDone = false; } onClose(); }).bounds(x, y + 48, w, 20).build());
            addRenderableWidget(Button.builder(Component.literal("Animation ab: " + fmt(minAnim)), b -> {
                long next = PRESETS[0];
                for (long p : PRESETS) if (p > minAnim) { next = p; break; }
                minAnim = next; save();
                b.setMessage(Component.literal("Animation ab: " + fmt(minAnim)));
            }).bounds(x, y + 80, w, 20).build());
            addRenderableWidget(Button.builder(Component.literal("Winstreak +1"), b -> {
                winstreak++; bestStreak = Math.max(bestStreak, winstreak); save();
            }).bounds(x, y + 104, w / 2 - 2, 20).build());
            addRenderableWidget(Button.builder(Component.literal("Winstreak zerstören"), b -> {
                winstreak = 0; save();
            }).bounds(x + w / 2 + 2, y + 104, w / 2 - 2, 20).build());
            addRenderableWidget(Button.builder(Component.literal("Schließen"), b -> onClose())
                .bounds(x, y + 136, w, 20).build());
        }
    }

    // ===== HUD =====
    static void label(GuiGraphicsExtractor g, Font font, String s, int x, int y, int color) {
        g.fill(x - 2, y - 2, x + font.width(s) + 2, y + 10, 0x90000000);
        g.text(font, s, x, y, color, true);
    }

    static String mmss(long ms) { long s = Math.max(0, ms / 1000); return String.format("%d:%02d", s / 60, s % 60); }

    static void render(GuiGraphicsExtractor g) {
        Minecraft mc = Minecraft.getInstance();
        int w = g.guiWidth(), h = g.guiHeight();
        Font font = mc.font;
        long now = System.currentTimeMillis();
        int y = 6;

        if (current >= 0 && baseline >= 0) {
            long diff = current - baseline;
            label(g, font, "Heute: " + (diff >= 0 ? "+" : "-") + fmt(Math.abs(diff)), 6, y, diff >= 0 ? 0xFF55FF55 : 0xFFFF5555);
            y += 14;
        }
        label(g, font, "Winstreak: " + winstreak + "  (Rekord " + bestStreak + ")", 6, y, 0xFFFFD34D); y += 14;

        if (aucActive) {
            label(g, font, "Auktion: " + aucItem, 6, y, 0xFFFFFFFF); y += 12;
            String top = "Noch kein Gebot";
            String bn = null; long ba = 0;
            for (var e : bids.entrySet()) if (e.getValue() > ba) { bn = e.getKey(); ba = e.getValue(); }
            if (bn != null) top = "Höchstgebot: " + fmt(ba) + " (" + bn + ")";
            label(g, font, top, 6, y, 0xFF9EE37D); y += 12;
            label(g, font, "Noch: " + mmss(aucEnd - now), 6, y, 0xFFFFAA55); y += 14;
        } else if (aucDone) {
            if (now - aucDoneAt > 180_000) aucDone = false;
            label(g, font, "Auktion vorbei: " + aucItem, 6, y, 0xFFFFFFFF); y += 12;
            label(g, font, aucWinner == null ? "Kein Gebot" : "Gewinner: " + aucWinner + " mit " + fmt(aucWinAmount), 6, y, 0xFF9EE37D); y += 14;
        }

        toasts.removeIf(t -> now - t.start > 5000);
        int ty = 6;
        for (Toast t : toasts) {
            int tw = font.width(t.text);
            g.fill(w - tw - 12, ty - 2, w - 4, ty + 11, 0xA0102010);
            g.text(font, "§a" + t.text, w - tw - 8, ty, 0xFFFFFFFF, true);
            ty += 15;
        }

        if (animName != null) {
            long t = now - animStart;
            if (t > ANIM_MS) { animName = null; return; }
            drawAnimation(g, font, w, h, t);
        }
    }

    // ===== 3D-Figur aus texturierten Quadern (Skin "Christmas Duck"), dreht sich leicht hin und her =====
    static final class Part {
        final int ox, oy, oz, w, h, d;
        final int[][] front, back, left, right;      // [Zeile][Spalte] als ARGB, 0 = durchsichtig
        Part(int ox, int oy, int oz, int w, int h, int d) {
            this.ox = ox; this.oy = oy; this.oz = oz; this.w = w; this.h = h; this.d = d;
            front = new int[h][w]; back = new int[h][w]; left = new int[h][d]; right = new int[h][d];
        }
    }

    static final String SKIN_B64 =
        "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";

    static final List<Part> MODEL = loadModel();

    static List<Part> loadModel() {
        try {
            BufferedImage img = ImageIO.read(new ByteArrayInputStream(Base64.getDecoder().decode(SKIN_B64)));
            List<Part> l = new ArrayList<>();
            //                 Bild  x   y   z   w  h  d   Basis-UV  Overlay-UV  kopfüber
            l.add(skinPart(img, -4, 20, -2, 4, 12, 4, 0, 16, 0, 32, false));     // rechtes Bein
            l.add(skinPart(img, 0, 20, -2, 4, 12, 4, 16, 48, 0, 48, false));     // linkes Bein
            l.add(skinPart(img, -7, 8, -2, 3, 12, 4, 40, 16, 40, 32, false));    // rechter Arm (hängt)
            l.add(skinPart(img, -4, 8, -2, 8, 12, 4, 16, 16, 16, 32, false));    // Körper
            l.add(skinPart(img, 4, -2, -2, 3, 12, 4, 32, 48, 48, 48, true));     // linker Arm (hoch)
            l.add(skinPart(img, -4, 0, -4, 8, 8, 8, 0, 0, 32, 0, false));        // Kopf mit Mütze
            l.add(solidPart(5, -14, -1, 2, 12, 2, 0x6B4A24));                    // Stab
            return l;
        } catch (Throwable e) {
            return fallbackModel();
        }
    }

    static List<Part> fallbackModel() {
        List<Part> l = new ArrayList<>();
        l.add(solidPart(-4, 20, -2, 4, 12, 4, 0xD8341A));
        l.add(solidPart(0, 20, -2, 4, 12, 4, 0xD8341A));
        l.add(solidPart(-7, 8, -2, 3, 12, 4, 0xE04020));
        l.add(solidPart(-4, 8, -2, 8, 12, 4, 0xE04020));
        l.add(solidPart(4, -2, -2, 3, 12, 4, 0xE04020));
        l.add(solidPart(-4, 0, -4, 8, 8, 8, 0xF0C8A0));
        l.add(solidPart(-4, -3, -4, 8, 3, 8, 0xD8341A));
        l.add(solidPart(5, -14, -1, 2, 12, 2, 0x6B4A24));
        return l;
    }

    static Part solidPart(int ox, int oy, int oz, int w, int h, int d, int rgb) {
        Part p = new Part(ox, oy, oz, w, h, d);
        int c = 0xFF000000 | rgb;
        for (int j = 0; j < h; j++) {
            Arrays.fill(p.front[j], c); Arrays.fill(p.back[j], c); Arrays.fill(p.left[j], c); Arrays.fill(p.right[j], c);
        }
        return p;
    }

    static Part skinPart(BufferedImage img, int ox, int oy, int oz, int w, int h, int d,
                         int bu, int bv, int ou, int ov, boolean flip) {
        Part p = new Part(ox, oy, oz, w, h, d);
        for (int j = 0; j < h; j++) {
            int jj = flip ? h - 1 - j : j;
            for (int i = 0; i < w; i++) {
                p.front[j][i] = tex(img, bu, bv, ou, ov, w, d, 0, i, jj, 0);
                p.back[j][i] = tex(img, bu, bv, ou, ov, w, d, 1, i, jj, 0);
            }
            for (int k = 0; k < d; k++) {
                p.left[j][k] = tex(img, bu, bv, ou, ov, w, d, 2, 0, jj, k);
                p.right[j][k] = tex(img, bu, bv, ou, ov, w, d, 3, 0, jj, k);
            }
        }
        return p;
    }

    /** Zweite Hautschicht (Mütze, Jacke ...) liegt über der ersten; wo sie durchsichtig ist, gilt die Basis. */
    static int tex(BufferedImage img, int bu, int bv, int ou, int ov, int w, int d, int face, int i, int j, int k) {
        int c = texel(img, ou, ov, w, d, face, i, j, k);
        if ((c >>> 24) < 128) c = texel(img, bu, bv, w, d, face, i, j, k);
        return (c >>> 24) < 128 ? 0 : c;
    }

    static int texel(BufferedImage img, int u, int v, int w, int d, int face, int i, int j, int k) {
        int x, y;
        if (face == 0)      { x = u + d + i;                   y = v + d + j; }   // vorn
        else if (face == 1) { x = u + d + w + d + (w - 1 - i); y = v + d + j; }   // hinten
        else if (face == 2) { x = u + d + w + k;               y = v + d + j; }   // Seite (x groß)
        else                { x = u + (d - 1 - k);             y = v + d + j; }   // Seite (x klein)
        if (x < 0 || y < 0 || x >= img.getWidth() || y >= img.getHeight()) return 0;
        return img.getRGB(x, y);
    }

    static int shade(int c, float m) {
        int r = Math.min(255, (int) (((c >> 16) & 255) * m)), gg = Math.min(255, (int) (((c >> 8) & 255) * m)), b = Math.min(255, (int) ((c & 255) * m));
        return 0xFF000000 | (r << 16) | (gg << 8) | b;
    }

    static double depthOf(Part p, double sa, double ca) {
        return -(p.ox + p.w / 2.0) * sa + (p.oz + p.d / 2.0) * ca;
    }

    static void drawFigure(GuiGraphicsExtractor g, float cx, float feetY, double ang, int S) {
        double ca = Math.cos(ang), sa = Math.sin(ang);
        List<Part> order = new ArrayList<>(MODEL);
        order.sort((a, b) -> Double.compare(depthOf(b, sa, ca), depthOf(a, sa, ca)));   // von hinten nach vorn
        for (Part p : order) {
            // Senkrechte Flächen bleiben beim Drehen Rechtecke -> saubere Kanten, keine Lücken
            boolean frontVisible = ca > 0;
            int[][] face = frontVisible ? p.front : p.back;
            double z = frontVisible ? p.oz : p.oz + p.d;
            for (int j = 0; j < p.h; j++) for (int i = 0; i < p.w; i++) {
                int c = face[j][i];
                if ((c >>> 24) < 128) continue;
                int x1 = (int) Math.round(cx + ((p.ox + i) * ca + z * sa) * S);
                int x2 = (int) Math.round(cx + ((p.ox + i + 1) * ca + z * sa) * S);
                int y1 = (int) Math.round(feetY + (p.oy + j - 32) * S);
                int y2 = (int) Math.round(feetY + (p.oy + j + 1 - 32) * S);
                g.fill(Math.min(x1, x2), y1, Math.max(x1, x2), y2, shade(c, 1.0f));
            }
            // eine Seitenfläche
            if (Math.abs(sa) > 0.02) {
                boolean xMax = sa > 0;
                int[][] side = xMax ? p.left : p.right;
                double x = xMax ? p.ox + p.w : p.ox;
                for (int j = 0; j < p.h; j++) for (int k = 0; k < p.d; k++) {
                    int c = side[j][k];
                    if ((c >>> 24) < 128) continue;
                    int x1 = (int) Math.round(cx + (x * ca + (p.oz + k) * sa) * S);
                    int x2 = (int) Math.round(cx + (x * ca + (p.oz + k + 1) * sa) * S);
                    int y1 = (int) Math.round(feetY + (p.oy + j - 32) * S);
                    int y2 = (int) Math.round(feetY + (p.oy + j + 1 - 32) * S);
                    g.fill(Math.min(x1, x2), y1, Math.max(x1, x2), y2, shade(c, 0.78f));
                }
            }
        }
    }

    static void drawAnimation(GuiGraphicsExtractor g, Font font, int w, int h, long t) {
        float in = Math.min(1f, t / 700f), out = t > ANIM_MS - 700 ? (ANIM_MS - t) / 700f : 1f;
        float k = Math.min(in, out);
        float ease = 1f - (float) Math.pow(1 - k, 3);

        // Schnee
        for (int i = 0; i < 40; i++) {
            float sx = ((i * 97) % Math.max(1, w)) + (float) Math.sin(t / 500.0 + i) * 8;
            float sy = ((t / 14f) + i * 53) % h;
            g.fill((int) sx, (int) sy, (int) sx + 2, (int) sy + 2, ((int) (150 * k) << 24) | 0xFFFFFF);
        }

        final int S = 4;                                   // Pixel pro Einheit
        float cx = w / 2f, feetY = (h - 10) + (1 - ease) * 260f;
        double ang = Math.sin(t / 700.0) * 0.45;
        drawFigure(g, cx, feetY, ang, S);

        // Schild oben auf dem Stab
        String name = animName, bold = "§l" + name, amt = fmt(animAmount);
        int sw = Math.max(90, Math.max(font.width(bold), font.width(amt)) + 18), sh = 30;
        int sx = (int) (cx + 6 * Math.cos(ang) * S) - sw / 2;
        int sy = (int) (feetY + (-14 - 32) * S) - sh;
        g.fill(sx + 2, sy + 3, sx + sw + 4, sy + sh + 3, 0x66000000);           // Schatten
        g.fill(sx - 2, sy - 2, sx + sw + 2, sy + sh + 2, 0xFF3B2A12);           // Rahmen
        g.fill(sx, sy, sx + sw, sy + sh, 0xFFD8B27A);                           // Holz
        g.fill(sx, sy, sx + sw, sy + 2, 0xFFE8C994);                            // Glanz
        g.text(font, bold, sx + (sw - font.width(bold)) / 2, sy + 6, 0xFF1A1A1A, false);
        g.text(font, amt, sx + (sw - font.width(amt)) / 2, sy + 18, 0xFF7A1010, false);
    }

    // ===== Hilfsfunktionen =====
    static long parse(String s) {
        s = s.replace(",", "").replace(" ", "").toUpperCase();
        if (s.isEmpty()) return 0;
        double mul = 1;
        char l = s.charAt(s.length() - 1);
        switch (l) { case 'K' -> mul = 1e3; case 'M' -> mul = 1e6; case 'B' -> mul = 1e9; case 'T' -> mul = 1e12; default -> {} }
        if (Character.isLetter(l)) s = s.substring(0, s.length() - 1);
        try { return Math.round(Double.parseDouble(s) * mul); } catch (Exception e) { return 0; }
    }

    static String fmt(long v) {
        if (v >= 1_000_000_000L) return String.format(Locale.US, "$%.2fB", v / 1e9);
        if (v >= 1_000_000L) return String.format(Locale.US, "$%.2fM", v / 1e6);
        if (v >= 1_000L) return String.format(Locale.US, "$%.1fK", v / 1e3);
        return "$" + v;
    }

    static void load() {
        try {
            if (!Files.exists(FILE)) return;
            JsonObject o = JsonParser.parseString(Files.readString(FILE)).getAsJsonObject();
            if (o.has("baseline")) baseline = o.get("baseline").getAsLong();
            if (o.has("date")) baselineDate = o.get("date").getAsString();
            if (o.has("min")) minAnim = o.get("min").getAsLong();
            if (o.has("streak")) winstreak = o.get("streak").getAsInt();
            if (o.has("best")) bestStreak = o.get("best").getAsInt();
        } catch (Exception ignored) {}
    }

    static void save() {
        try {
            JsonObject o = new JsonObject();
            o.addProperty("baseline", baseline); o.addProperty("date", baselineDate); o.addProperty("min", minAnim);
            o.addProperty("streak", winstreak); o.addProperty("best", bestStreak);
            Files.writeString(FILE, o.toString());
        } catch (Exception ignored) {}
    }
}
