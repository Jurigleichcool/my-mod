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

    // ===== 3D-Weihnachtsmann aus Voxeln (dreht sich leicht, Schild an einem Stab) =====
    record Vox(float x, float y, float z, int color) {}
    record Proj(float d, int x, int y, int c) {}
    static final List<Vox> MODEL = buildModel();

    static void box(List<Vox> l, int x0, int y0, int z0, int x1, int y1, int z1, int col) {
        for (int x = x0; x < x1; x++) for (int y = y0; y < y1; y++) for (int z = z0; z < z1; z++)
            if (x == x0 || x == x1 - 1 || y == y0 || y == y1 - 1 || z == z0 || z == z1 - 1)
                l.add(new Vox(x + 0.5f, y + 0.5f, z + 0.5f, col));
    }

    static List<Vox> buildModel() {
        final int RED = 0xD8341A, RED2 = 0xE04020, WHITE = 0xEDEDED, BLACK = 0x1E1E1E, GOLD = 0xE8C020,
                  SKIN = 0xF0C8A0, BEARD = 0xE8C040, BROWN = 0x6B4A24, DARK = 0x202020;
        List<Vox> l = new ArrayList<>();
        // Beine
        for (int lx : new int[]{-4, 0}) {
            box(l, lx, 20, -2, lx + 4, 28, 2, RED);
            box(l, lx, 28, -2, lx + 4, 30, 2, WHITE);
            box(l, lx, 30, -2, lx + 4, 32, 2, BLACK);
        }
        // Körper + Gürtel
        box(l, -4, 8, -2, 4, 15, 2, RED2);
        box(l, -4, 15, -2, 4, 17, 2, BLACK);
        box(l, -4, 17, -2, 4, 20, 2, RED2);
        box(l, -1, 15, -3, 1, 17, -2, GOLD);
        // linker Arm hängt
        box(l, -8, 8, -2, -4, 16, 2, RED2);
        box(l, -8, 16, -2, -4, 18, 2, WHITE);
        box(l, -8, 18, -2, -4, 20, 2, SKIN);
        // rechter Arm hoch, hält den Stab
        box(l, 4, 2, -2, 8, 10, 2, RED2);
        box(l, 4, 0, -2, 8, 2, 2, WHITE);
        box(l, 4, -2, -2, 8, 0, 2, SKIN);
        box(l, 5, -14, -1, 7, -2, 1, BROWN);
        // Kopf, Bart, Augen
        box(l, -4, 0, -4, 4, 4, 4, SKIN);
        box(l, -4, 4, -4, 4, 8, 4, BEARD);
        box(l, -3, 8, -4, 3, 11, -2, BEARD);
        box(l, -2, 3, -5, -1, 4, -4, DARK);
        box(l, 1, 3, -5, 2, 4, -4, DARK);
        // Mütze
        box(l, -4, -2, -4, 4, 0, 4, WHITE);
        box(l, -3, -5, -3, 3, -2, 3, RED);
        box(l, -2, -7, -2, 2, -5, 2, RED);
        box(l, -1, -9, -1, 1, -7, 1, WHITE);
        return l;
    }

    static int shade(int c, float m) {
        int r = Math.min(255, (int) (((c >> 16) & 255) * m)), gg = Math.min(255, (int) (((c >> 8) & 255) * m)), b = Math.min(255, (int) ((c & 255) * m));
        return 0xFF000000 | (r << 16) | (gg << 8) | b;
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

        final int S = 3;                                   // Pixel pro Voxel
        float cx = w / 2f, feetY = (h - 10) + (1 - ease) * 240f;
        double ang = Math.sin(t / 650.0) * 0.55, ca = Math.cos(ang), sa = Math.sin(ang);
        double pitch = 0.12, cp = Math.cos(pitch), sp = Math.sin(pitch);

        List<Proj> pr = new ArrayList<>(MODEL.size());
        for (Vox v : MODEL) {
            double x = v.x(), z = v.z(), y = v.y() - 32;
            double rx = x * ca + z * sa, d = -x * sa + z * ca;
            double ry = y * cp - d * sp;
            float m = (float) Math.max(0.55, Math.min(1.05, 0.88 - d * 0.03));
            if (((int) (v.x() + v.y() + v.z()) & 1) == 0) m *= 0.95f;
            pr.add(new Proj((float) d, (int) Math.round(cx + rx * S), (int) Math.round(feetY + ry * S), shade(v.color(), m)));
        }
        pr.sort((a, b) -> Float.compare(b.d(), a.d()));    // von hinten nach vorn
        for (Proj p : pr) g.fill(p.x(), p.y(), p.x() + S + 1, p.y() + S + 1, p.c());

        // Schild oben auf dem Stab
        String name = animName, bold = "§l" + name, amt = fmt(animAmount);
        int sw = Math.max(90, Math.max(font.width(bold), font.width(amt)) + 18), sh = 30;
        double poleX = 6 * ca;
        int sx = (int) (cx + poleX * S) - sw / 2;
        int sy = (int) (feetY + (-14 - 32) * S * cp) - sh;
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
