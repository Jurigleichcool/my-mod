package de.dawnpay;

import com.google.gson.*;
import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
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
    static long minAnim = 100_000_000L;                 // ab hier Santa-Animation (per /dawnpay min <Betrag> änderbar)
    static final long ANIM_MS = 6000;
    // Falls Donut SMP die Nachricht anders formuliert: hier anpassen
    static final Pattern PAY = Pattern.compile("(?i)(\\S{1,24})\\s+(?:paid|payed|sent)\\s+you\\s+\\$?\\s*([\\d.,]+\\s?[KMBT]?)");
    static final Pattern MONEY = Pattern.compile("(?i)money\\D{0,6}([\\d.,]+\\s?[KMBT]?)");

    static final Path FILE = FabricLoader.getInstance().getConfigDir().resolve("dawnpay.json");
    static long baseline = -1, current = -1;
    static String baselineDate = "";

    record Toast(String text, long start) {}
    static final List<Toast> toasts = new ArrayList<>();
    static String animName = null; static long animStart = 0, animAmount = 0;
    static KeyMapping ahKey;
    static String lastMsg = ""; static long lastMsgTime = 0;

    @Override public void onInitializeClient() {
        load();
        KeyMapping.Category cat = KeyMapping.Category.register(Identifier.fromNamespaceAndPath("dawnpay", "main"));
        ahKey = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.dawnpay.ah", InputConstants.Type.KEYSYM, 75 /* K */, cat));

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
            while (ahKey.consumeClick()) if (mc.player != null) mc.player.connection.sendCommand("ah");
        });

        ClientCommandRegistrationCallback.EVENT.register((dispatcher, ctx) -> dispatcher.register(
            ClientCommands.literal("dawnpay").then(ClientCommands.literal("test")
                .then(ClientCommands.argument("name", StringArgumentType.word())
                    .executes(c -> { onPay(StringArgumentType.getString(c, "name"), Math.max(150_000_000L, minAnim)); return 1; })))
            .then(ClientCommands.literal("min")
                .executes(c -> { c.getSource().sendFeedback(Component.literal("Animation ab " + fmt(minAnim))); return 1; })
                .then(ClientCommands.argument("betrag", StringArgumentType.word())
                    .executes(c -> {
                        long v = parse(StringArgumentType.getString(c, "betrag"));
                        if (v <= 0) { c.getSource().sendFeedback(Component.literal("Ungültiger Betrag. Beispiel: /dawnpay min 10M")); return 0; }
                        minAnim = v; save();
                        c.getSource().sendFeedback(Component.literal("Animation jetzt ab " + fmt(v)));
                        return 1; })))));

        HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("dawnpay", "hud"), (g, delta) -> render(g));
    }

    static void onPay(String from, long amount) {
        toasts.add(new Toast("+" + fmt(amount) + " von " + from, System.currentTimeMillis()));
        Minecraft mc = Minecraft.getInstance();
        mc.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.EXPERIENCE_ORB_PICKUP, 1.2f));
        if (amount >= minAnim) {
            animName = from; animAmount = amount; animStart = System.currentTimeMillis();
            mc.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.PLAYER_LEVELUP, 1f));
        }
    }

    // ===== Kontostand aus der Scoreboard-Seitenleiste lesen =====
    static void readScoreboard(Minecraft mc) {
        Scoreboard sb = mc.level.getScoreboard();
        Objective obj = sb.getDisplayObjective(DisplaySlot.SIDEBAR);
        if (obj == null) return;
        for (PlayerScoreEntry e : sb.listPlayerScores(obj)) {
            PlayerTeam team = sb.getPlayersTeam(e.owner());
            String line = PlayerTeam.formatNameForTeam(team, e.ownerName()).getString();
            Matcher m = MONEY.matcher(line);
            if (m.find()) {
                current = parse(m.group(1));
                String today = LocalDate.now().toString();
                if (baseline < 0 || !today.equals(baselineDate)) { baseline = current; baselineDate = today; save(); }
                return;
            }
        }
    }

    // ===== Rendering =====
    static void render(GuiGraphicsExtractor g) {
        Minecraft mc = Minecraft.getInstance();
        int w = g.guiWidth(), h = g.guiHeight();
        Font font = mc.font;

        if (current >= 0 && baseline >= 0) {
            long diff = current - baseline;
            String s = "Heute: " + (diff >= 0 ? "+" : "-") + fmt(Math.abs(diff));
            g.fill(4, 4, 8 + font.width(s), 16, 0x90000000);
            g.text(font, s, 6, 6, diff >= 0 ? 0xFF55FF55 : 0xFFFF5555, true);
        }

        long now = System.currentTimeMillis();
        toasts.removeIf(t -> now - t.start > 5000);
        int y = 22;
        for (Toast t : toasts) {
            int tw = font.width(t.text);
            g.fill(w - tw - 12, y - 2, w - 4, y + 11, 0xA0102010);
            g.text(font, "§a" + t.text, w - tw - 8, y, 0xFFFFFFFF, true);
            y += 15;
        }

        if (animName != null) {
            long t = now - animStart;
            if (t > ANIM_MS) { animName = null; return; }
            drawSanta(g, font, w, h, t);
        }
    }

    static void rect(GuiGraphicsExtractor g, int x, int y, int w, int h, int col) { g.fill(x, y, x + w, y + h, 0xFF000000 | col); }

    /** Pixel-Art-Weihnachtsmann (Farben wie auf dem Screenshot) mit hochgehaltenem Schild. */
    static void drawSanta(GuiGraphicsExtractor g, Font font, int w, int h, long t) {
        float in = Math.min(1f, t / 600f), out = t > ANIM_MS - 600 ? (ANIM_MS - t) / 600f : 1f;
        float ease = 1f - (float) Math.pow(1 - Math.min(in, out), 3);
        float scale = 4f;
        float bob = (float) Math.sin(t / 150.0) * 2f;
        float px = w / 2f - 16 * scale / 2f, py = h - ease * (34 * scale) + bob;

        var m = g.pose();
        m.pushMatrix(); m.translate(px, py); m.scale(scale, scale);
        // Beine + Stiefel
        rect(g, 4, 20, 4, 10, 0xD8341A); rect(g, 8, 20, 4, 10, 0xD8341A);
        rect(g, 4, 28, 4, 2, 0xE8E8E8); rect(g, 8, 28, 4, 2, 0xE8E8E8);
        rect(g, 4, 30, 4, 2, 0x202020); rect(g, 8, 30, 4, 2, 0x202020);
        // Körper + Gürtel
        rect(g, 4, 8, 8, 12, 0xE04020);
        rect(g, 4, 16, 8, 2, 0x151515); rect(g, 7, 15, 2, 4, 0xE0C020);
        // Arme (rechter hoch, hält Schild)
        rect(g, 0, 8, 4, 10, 0xE04020); rect(g, 0, 16, 4, 2, 0xE8E8E8);
        rect(g, 12, 2, 4, 8, 0xE04020); rect(g, 12, 0, 4, 2, 0xE8E8E8);
        // Kopf, Bart, Mütze
        rect(g, 4, 0, 8, 8, 0xF0C8A0);
        rect(g, 4, 4, 8, 4, 0xE8C040); rect(g, 5, 8, 6, 3, 0xE8C040);
        rect(g, 4, 0, 8, 2, 0xE8E8E8); rect(g, 4, -3, 8, 3, 0xD8341A);
        rect(g, 6, 3, 1, 1, 0x202020); rect(g, 9, 3, 1, 1, 0x202020);
        m.popMatrix();

        // Schild über der rechten Hand
        String name = animName, bold = "§l" + name;
        int sw = Math.max(70, font.width(name) + 14), sh = 24;
        int sx = (int) (px + 16 * scale) - 6, sy = (int) py - sh - 6;
        g.fill(sx + sw / 2 - 2, sy + sh, sx + sw / 2 + 2, sy + sh + 28, 0xFF6B4A24);
        g.fill(sx - 2, sy - 2, sx + sw + 2, sy + sh + 2, 0xFF3B2A12);
        g.fill(sx, sy, sx + sw, sy + sh, 0xFFC9A265);
        g.text(font, bold, sx + (sw - font.width(bold)) / 2, sy + 4, 0xFF1A1A1A, false);
        String amt = fmt(animAmount);
        g.text(font, amt, sx + (sw - font.width(amt)) / 2, sy + 14, 0xFF7A1010, false);
    }

    // ===== Hilfsfunktionen =====
    static long parse(String s) {
        s = s.replace(",", "").replace(" ", "").toUpperCase();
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
        try { if (Files.exists(FILE)) { JsonObject o = JsonParser.parseString(Files.readString(FILE)).getAsJsonObject();
            baseline = o.get("baseline").getAsLong(); baselineDate = o.get("date").getAsString();
            if (o.has("min")) minAnim = o.get("min").getAsLong(); } } catch (Exception ignored) {}
    }
    static void save() {
        try { JsonObject o = new JsonObject(); o.addProperty("baseline", baseline); o.addProperty("date", baselineDate); o.addProperty("min", minAnim);
            Files.writeString(FILE, o.toString()); } catch (Exception ignored) {}
    }
}
