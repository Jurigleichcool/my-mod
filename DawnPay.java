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
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.MouseButtonEvent;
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
import java.time.LocalTime;
import java.util.*;
import java.util.function.Supplier;
import java.util.regex.*;

public class DawnPay implements ClientModInitializer {
    // ===== Settings =====
    static long minAnim = 1L;             // animation for every payment of at least this much (change in menu or /dawnpay min <amount>)
    static final long ANIM_MS = 5000;
    static final int CONFIG_VERSION = 2;
    static final Pattern PAY = Pattern.compile("(?i)(\\S{1,24})\\s+(?:paid|payed|sent)\\s+you\\s+\\$?\\s*([\\d.,]+\\s?[KMBT]?)");
    static final Pattern MONEY = Pattern.compile("(?i)money\\D{0,6}([\\d.,]+\\s?[KMBT]?)");
    static final Pattern NUM_LINE = Pattern.compile("(?i)^[^\\p{L}\\d]*(\\d[\\d.,]*\\s?[KMBT]?)\\s*$");
    static final long[] PRESETS = {1L, 100_000L, 1_000_000L, 10_000_000L, 100_000_000L, 1_000_000_000L};

    static final Path FILE = FabricLoader.getInstance().getConfigDir().resolve("dawnpay.json");

    // ===== State =====
    static long baseline = -1, current = -1;
    static String baselineDate = "";
    static long sessionBase = -1, sessionStart = 0;
    static int winstreak = 0, bestStreak = 0;
    static int openMenuTab = -1;

    record Toast(String text, long start) {}
    record Pay(String name, long amount) {}
    static final List<Toast> toasts = new ArrayList<>();
    static final ArrayDeque<Pay> animQueue = new ArrayDeque<>();
    static final ArrayDeque<String> history = new ArrayDeque<>();
    static String animName = null; static long animStart = 0, animAmount = 0;
    static KeyMapping ahKey, menuKey;
    static String lastMsg = ""; static long lastMsgTime = 0;

    // Auction
    static boolean aucActive = false, aucDone = false;
    static String aucItem = "";
    static long aucEnd = 0, aucDoneAt = 0, aucWinAmount = 0;
    static String aucWinner = null;
    static final Map<String, Long> bids = new LinkedHashMap<>();

    @Override public void onInitializeClient() {
        load();
        KeyMapping.Category cat = KeyMapping.Category.register(Identifier.fromNamespaceAndPath("dawnpay", "main"));
        ahKey = KeyMappingHelper.registerKeyMapping(new KeyMapping("Open auction house (/ah)", InputConstants.Type.KEYSYM, 75 /* K */, cat));
        menuKey = KeyMappingHelper.registerKeyMapping(new KeyMapping("Open DawnPay menu", InputConstants.Type.KEYSYM, 77 /* M */, cat));

        ClientReceiveMessageEvents.GAME.register((msg, overlay) -> {
            String text = msg.getString();
            Matcher m = PAY.matcher(text);
            if (!m.find()) return;
            long now = System.currentTimeMillis();
            if (text.equals(lastMsg) && now - lastMsgTime < 1500) return;   // ignore duplicates (e.g. action bar)
            lastMsg = text; lastMsgTime = now;
            onPay(m.group(1), parse(m.group(2)));
        });

        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            if (mc.level != null && mc.player != null && mc.player.tickCount % 20 == 0) readScoreboard(mc);
            if (aucActive && System.currentTimeMillis() >= aucEnd) finishAuction();
            while (ahKey.consumeClick()) if (mc.player != null) mc.player.connection.sendCommand("ah");
            while (menuKey.consumeClick()) if (mc.player != null && mc.gui.screen() == null) openMenuTab = 0;
            if (openMenuTab != -1 && mc.player != null && mc.gui.screen() == null) {
                int tab = openMenuTab; openMenuTab = -1;
                mc.gui.setScreen(tab == -2 ? new HudEditScreen() : new MenuScreen(tab));
            }
        });

        ClientCommandRegistrationCallback.EVENT.register((dispatcher, ctx) -> {
            dispatcher.register(ClientCommands.literal("dawnpay")
                .then(ClientCommands.literal("test")
                    .then(ClientCommands.argument("name", StringArgumentType.word())
                        .executes(c -> { testAnimation(StringArgumentType.getString(c, "name")); return 1; })))
                .then(ClientCommands.literal("menu").executes(c -> { openMenuTab = 0; return 1; }))
                .then(ClientCommands.literal("hud").executes(c -> { openMenuTab = -2; return 1; }))
                .then(ClientCommands.literal("min")
                    .executes(c -> fb(c, "Animation for payments of at least " + fmt(minAnim)))
                    .then(ClientCommands.argument("amount", StringArgumentType.word())
                        .executes(c -> {
                            long v = parse(StringArgumentType.getString(c, "amount"));
                            if (v <= 0) return fb(c, "Invalid amount. Example: /dawnpay min 10M");
                            minAnim = v; save();
                            return fb(c, "Animation now for payments of at least " + fmt(v));
                        })))
                .then(ClientCommands.literal("auction")
                    .then(ClientCommands.literal("start")
                        .then(ClientCommands.argument("minutes", IntegerArgumentType.integer(1, 180))
                            .executes(c -> {
                                boolean ok = startAuction(IntegerArgumentType.getInteger(c, "minutes"));
                                return fb(c, ok ? "Auction started: " + aucItem : "Hold the item you want to auction!");
                            })))
                    .then(ClientCommands.literal("stop").executes(c -> { if (aucActive) finishAuction(); return fb(c, "Auction ended."); }))
                    .then(ClientCommands.literal("clear").executes(c -> { aucDone = false; aucActive = false; return fb(c, "Auction display cleared."); }))));

            dispatcher.register(ClientCommands.literal("auctions").executes(c -> { openMenuTab = 0; return 1; }));

            dispatcher.register(ClientCommands.literal("winstreak")
                .executes(c -> {
                    winstreak++; bestStreak = Math.max(bestStreak, winstreak); save();
                    return fb(c, "Win streak: " + winstreak + " (best: " + bestStreak + ")");
                })
                .then(ClientCommands.literal("destroy").executes(c -> {
                    int old = winstreak; winstreak = 0; save();
                    return fb(c, "Win streak destroyed. It was at " + old + ".");
                })));
        });

        HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("dawnpay", "hud"), (g, delta) -> render(g));
    }

    static int fb(CommandContext<FabricClientCommandSource> c, String t) { c.getSource().sendFeedback(Component.literal(t)); return 1; }
    static void info(String t) { toasts.add(new Toast(t, System.currentTimeMillis())); }

    // ===== Payments =====
    static void onPay(String from, long amount) {
        info("+" + fmt(amount) + " from " + from);
        LocalTime lt = LocalTime.now();
        history.addFirst(String.format("%02d:%02d  %s  +%s", lt.getHour(), lt.getMinute(), from, fmt(amount)));
        while (history.size() > 20) history.removeLast();
        Minecraft.getInstance().getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.EXPERIENCE_ORB_PICKUP, 1.2f));
        if (aucActive) bids.merge(from, amount, Long::sum);
        if (amount >= minAnim) queueAnim(from, amount);
    }

    static void testAnimation(String name) {
        info("+" + fmt(1_234_567) + " from " + name + " (test)");
        queueAnim(name, 1_234_567);
    }

    static void queueAnim(String name, long amount) {
        if (animName == null) startAnim(name, amount);
        else if (animQueue.size() < 8) animQueue.add(new Pay(name, amount));
    }

    static void startAnim(String name, long amount) {
        animName = name; animAmount = amount; animStart = System.currentTimeMillis();
        Minecraft.getInstance().getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.PLAYER_LEVELUP, 1f));
    }

    // ===== Auction =====
    static boolean startAuction(int minutes) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) return false;
        var stack = mc.player.getMainHandItem();
        if (stack.isEmpty()) { info("Hold the item you want to auction!"); return false; }
        aucItem = stack.getHoverName().getString() + (stack.getCount() > 1 ? " x" + stack.getCount() : "");
        bids.clear(); aucActive = true; aucDone = false; aucWinner = null; aucWinAmount = 0;
        aucEnd = System.currentTimeMillis() + minutes * 60_000L;
        info("Auction started: " + aucItem + " (" + minutes + " min)");
        return true;
    }

    static void finishAuction() {
        aucActive = false; aucDone = true; aucDoneAt = System.currentTimeMillis();
        aucWinner = null; aucWinAmount = 0;
        for (var e : bids.entrySet()) if (e.getValue() > aucWinAmount) { aucWinner = e.getKey(); aucWinAmount = e.getValue(); }
        Minecraft.getInstance().getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.PLAYER_LEVELUP, 1f));
        info(aucWinner == null ? "Auction over: no bids" : "Auction over: " + aucWinner + " wins with " + fmt(aucWinAmount));
    }

    static List<Map.Entry<String, Long>> sortedBids() {
        List<Map.Entry<String, Long>> l = new ArrayList<>(bids.entrySet());
        l.sort((a, b) -> Long.compare(b.getValue(), a.getValue()));
        return l;
    }

    // ===== Read balance from the scoreboard sidebar =====
    static void readScoreboard(Minecraft mc) {
        Scoreboard sb = mc.level.getScoreboard();
        Objective obj = sb.getDisplayObjective(DisplaySlot.SIDEBAR);
        if (obj == null) return;
        List<PlayerScoreEntry> list = new ArrayList<>(sb.listPlayerScores(obj));
        list.sort(Comparator.comparingInt(PlayerScoreEntry::value).reversed());   // top line first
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
        if (sessionBase < 0) { sessionBase = current; sessionStart = System.currentTimeMillis(); }
        String today = LocalDate.now().toString();
        if (baseline < 0 || !today.equals(baselineDate)) { baseline = current; baselineDate = today; save(); }
    }

    // ===== Christmas menu =====
    static class Btn {
        final int x, y, w, h; final Supplier<String> label; final Runnable action; boolean active;
        Btn(int x, int y, int w, int h, Supplier<String> label, Runnable action) {
            this.x = x; this.y = y; this.w = w; this.h = h; this.label = label; this.action = action;
        }
        boolean hit(double mx, double my) { return mx >= x && mx < x + w && my >= y && my < y + h; }
    }

    static class MenuScreen extends Screen {
        static final int PW = 340, PH = 220;
        int tab, px, py;
        final List<Btn> btns = new ArrayList<>();

        MenuScreen(int tab) { super(Component.literal("DawnPay")); this.tab = tab; }

        @Override protected void init() {
            px = (this.width - PW) / 2; py = (this.height - PH) / 2;
            build();
        }

        void build() {
            btns.clear();
            String[] names = {"Auctions", "Profit", "Streak", "HUD", "Settings"};
            int tw = (PW - 20 - 16) / 5;
            for (int i = 0; i < 5; i++) {
                final int idx = i;
                Btn b = new Btn(px + 10 + i * (tw + 4), py + 26, tw, 18, () -> names[idx], () -> { tab = idx; build(); });
                b.active = i == tab;
                btns.add(b);
            }
            int x = px + 10, cw = PW - 20, y = py + 52;
            if (tab == 0) {
                int bw = (cw - 8) / 3;
                btns.add(new Btn(x, y, bw, 18, () -> "Start 5 min", () -> startAuction(5)));
                btns.add(new Btn(x + bw + 4, y, bw, 18, () -> "Start 10 min", () -> startAuction(10)));
                btns.add(new Btn(x + 2 * (bw + 4), y, bw, 18, () -> "Start 30 min", () -> startAuction(30)));
                btns.add(new Btn(x, y + 22, cw, 18, () -> "End auction", () -> { if (aucActive) finishAuction(); else aucDone = false; }));
            } else if (tab == 1) {
                btns.add(new Btn(x, y, cw, 18, () -> "Reset today's start balance", () -> { if (current >= 0) { baseline = current; baselineDate = LocalDate.now().toString(); save(); } }));
            } else if (tab == 2) {
                int hw = (cw - 4) / 2;
                btns.add(new Btn(x, y, hw, 18, () -> "+1 Win", () -> { winstreak++; bestStreak = Math.max(bestStreak, winstreak); save(); }));
                btns.add(new Btn(x + hw + 4, y, hw, 18, () -> "Destroy streak", () -> { winstreak = 0; save(); }));
            } else if (tab == 3) {
                btns.add(new Btn(x, y, cw, 18, () -> "Move windows (drag them)", () -> Minecraft.getInstance().gui.setScreen(new HudEditScreen())));
                for (int i = 0; i < 3; i++) {
                    final int id = i;
                    btns.add(new Btn(x, y + 22 * (i + 1), cw, 18, () -> W_NAMES[id] + " window: " + stateName(id), () -> cycleWidget(id)));
                }
            } else {
                btns.add(new Btn(x, y, cw, 18, () -> "Animation from: " + fmt(minAnim), () -> {
                    long next = PRESETS[0];
                    for (long p : PRESETS) if (p > minAnim) { next = p; break; }
                    minAnim = next; save();
                }));
                btns.add(new Btn(x, y + 22, cw, 18, () -> "Test animation", () -> testAnimation("Santa")));
            }
            btns.add(new Btn(px + PW / 2 - 40, py + PH - 24, 80, 16, () -> "Close", this::onClose));
        }

        @Override public void extractRenderState(GuiGraphicsExtractor g, int mx, int my, float delta) {
            super.extractRenderState(g, mx, my, delta);
            long now = System.currentTimeMillis();
            // candy-cane frame
            g.fill(px - 3, py - 3, px + PW + 3, py + PH + 3, 0xFFFFFFFF);
            for (int x = px - 3; x < px + PW + 3; x += 8) {
                int col = (((x - px + 3) / 8) & 1) == 0 ? 0xFFC62832 : 0xFFFFFFFF;
                int x2 = Math.min(x + 8, px + PW + 3);
                g.fill(x, py - 3, x2, py, col); g.fill(x, py + PH, x2, py + PH + 3, col);
            }
            for (int y = py - 3; y < py + PH + 3; y += 8) {
                int col = (((y - py + 3) / 8) & 1) == 0 ? 0xFFC62832 : 0xFFFFFFFF;
                int y2 = Math.min(y + 8, py + PH + 3);
                g.fill(px - 3, y, px, y2, col); g.fill(px + PW, y, px + PW + 3, y2, col);
            }
            g.fill(px, py, px + PW, py + PH, 0xF0123B26);
            // falling snow
            for (int i = 0; i < 36; i++) {
                int sx = px + 4 + (int) (((i * 61) % (PW - 8)) + Math.sin(now / 700.0 + i) * 5);
                int sy = py + (int) (((now / 28) + i * 37) % PH);
                g.fill(sx, sy, sx + 2, sy + 2, 0x88FFFFFF);
            }
            String title = "* Merry Christmas! *";
            g.text(font, title, px + (PW - font.width(title)) / 2, py + 9, 0xFFFFD34D, true);

            for (Btn b : btns) {
                boolean hover = b.hit(mx, my);
                int base = b.active ? 0xFF2E8B4E : hover ? 0xFFD93A44 : 0xFFB3202A;
                g.fill(b.x - 1, b.y - 1, b.x + b.w + 1, b.y + b.h + 1, 0xFF0E2A1A);      // dark-green outline
                g.fill(b.x, b.y, b.x + b.w, b.y + b.h, base);
                g.fill(b.x, b.y, b.x + b.w, b.y + 2, 0xCCFFFFFF);                         // snow cap
                g.fill(b.x, b.y + b.h - 2, b.x + b.w, b.y + b.h, b.active ? 0xFF1F6137 : 0xFF7A1019);
                String s = b.label.get();
                g.text(font, s, b.x + (b.w - font.width(s)) / 2, b.y + (b.h - 8) / 2 + 1, 0xFFFFFFFF, true);
            }

            int tx = px + 12, ty = py + 100;
            if (tab == 0) {
                if (aucActive) {
                    line(g, "Item: " + aucItem, tx, ty, 0xFFFFFFFF); ty += 11;
                    line(g, "Time left: " + mmss(aucEnd - now), tx, ty, 0xFFFFAA55); ty += 11;
                    var top = sortedBids();
                    if (top.isEmpty()) line(g, "No bids yet - bids are payments you receive.", tx, ty, 0xFFB8C7BC);
                    for (int i = 0; i < Math.min(5, top.size()); i++) {
                        line(g, (i + 1) + ". " + top.get(i).getKey() + "  " + fmt(top.get(i).getValue()), tx, ty, i == 0 ? 0xFF9EE37D : 0xFFFFFFFF);
                        ty += 11;
                    }
                } else if (aucDone) {
                    line(g, "Last auction: " + aucItem, tx, ty, 0xFFFFFFFF); ty += 11;
                    line(g, aucWinner == null ? "No bids." : "Winner: " + aucWinner + " with " + fmt(aucWinAmount), tx, ty, 0xFF9EE37D); ty += 11;
                    line(g, "Give the item to the winner yourself.", tx, ty, 0xFFB8C7BC);
                } else {
                    line(g, "Hold the item you want to sell and press Start.", tx, ty, 0xFFFFFFFF); ty += 11;
                    line(g, "The highest total payment you receive wins.", tx, ty, 0xFFB8C7BC);
                }
            } else if (tab == 1) {
                long diff = (current >= 0 && baseline >= 0) ? current - baseline : 0;
                line(g, "Today: " + (diff >= 0 ? "+" : "-") + fmt(Math.abs(diff)), tx, ty, diff >= 0 ? 0xFF55FF55 : 0xFFFF5555); ty += 11;
                line(g, "Balance: " + (current >= 0 ? fmt(current) : "unknown"), tx, ty, 0xFFFFFFFF); ty += 11;
                if (sessionBase >= 0 && current >= 0) {
                    long sd = current - sessionBase;
                    double hours = Math.max(0.01, (now - sessionStart) / 3_600_000.0);
                    long perHour = Math.round(sd / hours);
                    line(g, "Session: " + (sd >= 0 ? "+" : "-") + fmt(Math.abs(sd)) + "   (" + (perHour >= 0 ? "+" : "-") + fmt(Math.abs(perHour)) + "/h)", tx, ty, 0xFFFFFFFF);
                    ty += 11;
                }
                line(g, "Recent payments:", tx, ty, 0xFFFFD34D); ty += 11;
                int n = 0;
                for (String h : history) { if (n++ >= 5) break; line(g, h, tx, ty, 0xFFB8C7BC); ty += 10; }
                if (history.isEmpty()) line(g, "None yet.", tx, ty, 0xFFB8C7BC);
            } else if (tab == 2) {
                line(g, "Current streak: " + winstreak, tx, ty, 0xFFFFD34D); ty += 11;
                line(g, "Best streak: " + bestStreak, tx, ty, 0xFFFFFFFF); ty += 16;
                line(g, "/winstreak  - add a win", tx, ty, 0xFFB8C7BC); ty += 11;
                line(g, "/winstreak destroy  - reset the streak", tx, ty, 0xFFB8C7BC);
            } else if (tab == 3) {
                ty = py + 142;
                line(g, "Each window has its own design: Christmas, Halloween or Summer.", tx, ty, 0xFFFFFFFF); ty += 11;
                line(g, "Click a window button to switch design; after the last one it hides.", tx, ty, 0xFFB8C7BC); ty += 11;
                line(g, "Open the editor with the first button or /dawnpay hud.", tx, ty, 0xFFB8C7BC);
            } else {
                line(g, "Payment animation for every payment of at least " + fmt(minAnim), tx, ty, 0xFFFFFFFF); ty += 11;
                line(g, "Change it here or with /dawnpay min <amount>", tx, ty, 0xFFB8C7BC); ty += 16;
                line(g, "Keys: M = menu, K = /ah   (change in Controls)", tx, ty, 0xFFB8C7BC); ty += 11;
                line(g, "Commands: /auctions, /winstreak, /dawnpay hud | test | min", tx, ty, 0xFFB8C7BC);
            }
        }

        void line(GuiGraphicsExtractor g, String s, int x, int y, int color) { g.text(font, s, x, y, color, true); }

        @Override public boolean mouseClicked(MouseButtonEvent event, boolean doubled) {
            for (Btn b : new ArrayList<>(btns)) if (b.hit(event.x(), event.y())) { b.action.run(); return true; }
            return super.mouseClicked(event, doubled);
        }
    }

    // ===== HUD windows: draggable, each with its own seasonal design =====
    static final int W_STREAK = 0, W_PROFIT = 1, W_AUCTION = 2;
    static final String[] W_NAMES = {"Win Streak", "Profit", "Auction"};
    static final String[] THEMES = {"Christmas", "Halloween", "Summer"};
    static final int[] wx = {6, 6, 6}, wy = {6, 76, 146}, wth = {0, 0, 0};
    static final boolean[] wshow = {true, true, true};
    // colours per design: title, text, good, bad, dim, big number
    static final int[][] PAL = {
        {0xFFFFD34D, 0xFFFFFFFF, 0xFF7CFF8A, 0xFFFF7A7A, 0xFFB8D8C0, 0xFFFFFFFF},   // Christmas
        {0xFFFF9A2E, 0xFFEADCF5, 0xFFA6F27A, 0xFFFF6B6B, 0xFFA08BBF, 0xFFFF8A1F},   // Halloween
        {0xFF083050, 0xFF0B3A5B, 0xFF0A7A2A, 0xFFB3202A, 0xFF2A6C94, 0xFFE2561B}};  // Summer

    static final String[] PUMPKIN = {"....GG....", "..OOGGOO..", ".OOOOOOOO.", "OOKOOOOKOO", "OOOOKKOOOO", "OOKOOOOKOO", "OOOKKKKOOO", ".OOOOOOOO.", "..OOOOOO.."};
    static final String[] BAT_UP = {"X.....X", "XX.X.XX", ".XXXXX."};
    static final String[] BAT_DOWN = {"..XXX..", ".XXXXX.", "X.X.X.X"};
    static final String[] SUN = {"....R....", ".R.YYY.R.", "..YYYYY..", ".YYYYYYY.", "RYYYYYYYR", ".YYYYYYY.", "..YYYYY..", ".R.YYY.R.", "....R...."};
    static final String[] BOAT = {"...W...", "..WW...", ".WWW...", "WWWW...", "...B...", "BBBBBBB", ".BBBBB."};

    record Line(String text, int kind) {}                 // kind: 0 normal, 1 good, 2 bad, 3 dim
    record Content(String title, String big, List<Line> lines) {}

    static int seasonTheme() {
        int m = LocalDate.now().getMonthValue();
        return m == 10 ? 1 : (m >= 5 && m <= 8) ? 2 : 0;
    }

    static String signed(long v) { return (v >= 0 ? "+" : "-") + fmt(Math.abs(v)); }
    static String trunc(String s, int n) { return s.length() <= n ? s : s.substring(0, n - 2) + ".."; }

    static String stateName(int id) { return wshow[id] ? THEMES[wth[id]] : "Hidden"; }

    static void cycleWidget(int id) {
        if (!wshow[id]) { wshow[id] = true; wth[id] = 0; }
        else if (wth[id] < THEMES.length - 1) wth[id]++;
        else wshow[id] = false;
        save();
    }

    static Content content(int id, boolean sample) {
        long now = System.currentTimeMillis();
        List<Line> l = new ArrayList<>();
        if (id == W_STREAK) {
            l.add(new Line("Best: " + bestStreak, 3));
            return new Content("Win Streak", String.valueOf(winstreak), l);
        }
        if (id == W_PROFIT) {
            long diff = (current >= 0 && baseline >= 0) ? current - baseline : 0;
            l.add(new Line("Today: " + signed(diff), diff >= 0 ? 1 : 2));
            if (sessionBase >= 0 && current >= 0) {
                long sd = current - sessionBase;
                l.add(new Line("Session: " + signed(sd), sd >= 0 ? 1 : 2));
                if (now - sessionStart >= 60_000) {
                    double hours = (now - sessionStart) / 3_600_000.0;
                    l.add(new Line(signed(Math.round(sd / hours)) + " / hour", 3));
                } else l.add(new Line("-- / hour", 3));
            } else l.add(new Line("Waiting for balance...", 3));
            return new Content("Profit", null, l);
        }
        if (aucActive) {
            String bn = null; long ba = 0;
            for (var e : bids.entrySet()) if (e.getValue() > ba) { bn = e.getKey(); ba = e.getValue(); }
            l.add(new Line(trunc(aucItem, 22), 0));
            l.add(bn == null ? new Line("No bids yet", 3) : new Line("Top: " + fmt(ba) + " (" + trunc(bn, 10) + ")", 1));
            l.add(new Line("Time left: " + mmss(aucEnd - now), 0));
            return new Content("Auction", null, l);
        }
        if (aucDone) {
            if (now - aucDoneAt > 180_000) aucDone = false;
            else {
                l.add(new Line(trunc(aucItem, 22), 0));
                l.add(aucWinner == null ? new Line("No bids", 3) : new Line(trunc(aucWinner, 12) + " won " + fmt(aucWinAmount), 1));
                return new Content("Auction over", null, l);
            }
        }
        if (sample) {
            l.add(new Line("Diamond Sword", 0));
            l.add(new Line("Top: $2.50M (Steve)", 1));
            l.add(new Line("Time left: 4:32", 0));
            return new Content("Auction", null, l);
        }
        return null;
    }

    static int[] measure(Font font, Content c) {
        int w = Math.max(112, font.width(c.title()) + 44);
        if (c.big() != null) w = Math.max(w, font.width(c.big()) * 2 + 28);
        for (Line ln : c.lines()) w = Math.max(w, font.width(ln.text()) + 22);
        int h = 18 + (c.big() != null ? 20 : 0) + c.lines().size() * 11 + 15;
        return new int[]{w, h};
    }

    static void clampWidget(int id, int w, int h, int sw, int sh) {
        wx[id] = Math.max(0, Math.min(wx[id], sw - w));
        wy[id] = Math.max(0, Math.min(wy[id], sh - h));
    }

    static int lerpC(int a, int b, float t) {
        int r = (int) (((a >> 16) & 255) * (1 - t) + ((b >> 16) & 255) * t);
        int gg = (int) (((a >> 8) & 255) * (1 - t) + ((b >> 8) & 255) * t);
        int bl = (int) ((a & 255) * (1 - t) + (b & 255) * t);
        return 0xFF000000 | (r << 16) | (gg << 8) | bl;
    }

    static void fillV(GuiGraphicsExtractor g, int x, int y, int w, int h, int c1, int c2) {
        int n = Math.max(2, Math.min(10, h / 3));
        for (int i = 0; i < n; i++) g.fill(x, y + h * i / n, x + w, y + h * (i + 1) / n, lerpC(c1, c2, i / (float) (n - 1)));
    }

    static void sprite(GuiGraphicsExtractor g, int x, int y, String[] rows, String keys, int[] cols) {
        for (int j = 0; j < rows.length; j++) for (int i = 0; i < rows[j].length(); i++) {
            int k = keys.indexOf(rows[j].charAt(i));
            if (k >= 0) g.fill(x + i, y + j, x + i + 1, y + j + 1, cols[k]);
        }
    }

    static void bgChristmas(GuiGraphicsExtractor g, int x, int y, int w, int h, long now) {
        g.fill(x - 2, y - 2, x + w + 2, y + h + 2, 0xFFFFFFFF);                      // candy-cane border
        for (int i = x - 2, k = 0; i < x + w + 2; i += 5, k++) if ((k & 1) == 0) {
            int e = Math.min(i + 5, x + w + 2);
            g.fill(i, y - 2, e, y, 0xFFC62832); g.fill(i, y + h, e, y + h + 2, 0xFFC62832);
        }
        for (int j = y - 2, k = 0; j < y + h + 2; j += 5, k++) if ((k & 1) == 0) {
            int e = Math.min(j + 5, y + h + 2);
            g.fill(x - 2, j, x, e, 0xFFC62832); g.fill(x + w, j, x + w + 2, e, 0xFFC62832);
        }
        fillV(g, x, y, w, h, 0xFF184D2E, 0xFF0C2E1B);
        g.fill(x, y, x + w, y + 2, 0xFFFFFFFF);                                       // snow on top
        for (int i = x + 2, k = 0; i < x + w - 4; i += 7, k++) g.fill(i, y + 2, i + 4, y + 3 + (k * 5) % 3, 0xFFFFFFFF);
        for (int k = 0; k < 9; k++) {                                                 // falling snow
            int sx = x + 3 + (k * 37) % Math.max(1, w - 6);
            int sy = y + 16 + (int) (((now / 45) + k * 23) % Math.max(1, h - 30));
            g.fill(sx, sy, sx + 1, sy + 1, 0xAAFFFFFF);
        }
        int gy = y + h - 7;                                                           // snowy ground
        g.fill(x, gy, x + w, y + h, 0xFFEFF6FF);
        for (int i = x + 3; i < x + w - 3; i += 9) g.fill(i, gy - 1, i + 4, gy, 0xFFEFF6FF);
        int gx = x + 7;                                                               // gift
        g.fill(gx, gy - 6, gx + 7, gy, 0xFFC62832);
        g.fill(gx + 3, gy - 6, gx + 4, gy, 0xFFFFD34D);
        g.fill(gx, gy - 4, gx + 7, gy - 3, 0xFFFFD34D);
        g.fill(gx + 1, gy - 8, gx + 3, gy - 6, 0xFFFFD34D); g.fill(gx + 4, gy - 8, gx + 6, gy - 6, 0xFFFFD34D);
        int tx = x + w - 15, t0 = gy - 10;                                            // tree
        boolean blink = ((now / 500) & 1) == 0;
        g.fill(tx + 3, t0 - 1, tx + 4, t0, 0xFFFFE04D);
        g.fill(tx + 2, t0, tx + 5, t0 + 2, 0xFF2E9B4E);
        g.fill(tx + 1, t0 + 2, tx + 6, t0 + 4, 0xFF2E9B4E);
        g.fill(tx, t0 + 4, tx + 7, t0 + 7, 0xFF2E9B4E);
        g.fill(tx + 3, t0 + 7, tx + 4, gy, 0xFF6B4A24);
        g.fill(tx + 2, t0 + 5, tx + 3, t0 + 6, blink ? 0xFFFF4040 : 0xFFFFE04D);
        g.fill(tx + 5, t0 + 4, tx + 6, t0 + 5, blink ? 0xFFFFE04D : 0xFFFF4040);
    }

    static void bgHalloween(GuiGraphicsExtractor g, int x, int y, int w, int h, long now) {
        int edge = ((now / 600) & 1) == 0 ? 0xFFFF7A1A : 0xFFE0620F;
        g.fill(x - 2, y - 2, x + w + 2, y + h + 2, edge);
        g.fill(x - 1, y - 1, x + w + 1, y + h + 1, 0xFF3A1A5C);
        fillV(g, x, y, w, h, 0xFF21113A, 0xFF0E0719);
        for (int k = 0; k < 6; k++) if (((now / 500) + k) % 3 != 0) {                 // twinkling stars
            int sx = x + 14 + (k * 41) % Math.max(1, w - 28), sy = y + 17 + (k * 13) % Math.max(1, h - 34);
            g.fill(sx, sy, sx + 1, sy + 1, 0x99FFE9A8);
        }
        int web = 0x55FFFFFF;                                                         // cobweb
        for (int i = 0; i < 15; i++) {
            g.fill(x + i, y, x + i + 1, y + 1, web);
            g.fill(x, y + i, x + 1, y + i + 1, web);
            g.fill(x + i, y + i, x + i + 1, y + i + 1, web);
        }
        for (int r = 5; r <= 14; r += 4) for (int i = 0; i <= r; i++) g.fill(x + r - i, y + i, x + r - i + 1, y + i + 1, web);
        sprite(g, x + w - 14, y + 3, PUMPKIN, "GOK", new int[]{0xFF3FA34D, 0xFFFF8A1F, 0xFF1A0A00});
        int gy = y + h - 7;                                                           // graveyard
        g.fill(x, gy, x + w, y + h, 0xFF07030D);
        for (int sx : new int[]{x + 8, x + 20}) {
            g.fill(sx, gy - 5, sx + 6, gy, 0xFF77728C);
            g.fill(sx + 1, gy - 6, sx + 5, gy - 5, 0xFF77728C);
            g.fill(sx + 2, gy - 4, sx + 4, gy - 3, 0xFF4B4760);
        }
        int bx = x + 4 + (int) ((now / 45) % Math.max(1, w - 18));                    // flying bat
        int by = y + h - 20 + (int) Math.round(Math.sin(now / 280.0) * 3);
        sprite(g, bx, by, ((now / 220) & 1) == 0 ? BAT_UP : BAT_DOWN, "X", new int[]{0xFFB49AD8});
    }

    static void bgSummer(GuiGraphicsExtractor g, int x, int y, int w, int h, long now) {
        g.fill(x - 2, y - 2, x + w + 2, y + h + 2, 0xFFF5C25A);
        g.fill(x - 1, y - 1, x + w + 1, y + h + 1, 0xFFFFF1C2);
        fillV(g, x, y, w, h, 0xFF3DAEEA, 0xFF9BE0FA);
        boolean rays = ((now / 450) & 1) == 0;                                        // sun
        sprite(g, x + w - 14, y + 3, SUN, rays ? "YR" : "Y", new int[]{0xFFFFD83A, 0xFFFFEE9A});
        int cx = x + 6 + (int) ((now / 110) % Math.max(1, w - 30));                   // cloud
        g.fill(cx + 3, y + 3, cx + 10, y + 5, 0xDDFFFFFF);
        g.fill(cx, y + 5, cx + 13, y + 7, 0xDDFFFFFF);
        int sea = y + h - 9;                                                          // sea + sand
        g.fill(x, sea, x + w, y + h - 4, 0xFF2E86C8);
        for (int i = x - 6 + (int) ((now / 150) % 6); i < x + w; i += 6) {
            int a = Math.max(i, x), b = Math.min(i + 3, x + w);
            if (b > a) g.fill(a, sea, b, sea + 1, 0xCCFFFFFF);
        }
        g.fill(x, y + h - 4, x + w, y + h, 0xFFF3D69B);
        for (int i = x + 5; i < x + w - 3; i += 11) g.fill(i, y + h - 2, i + 1, y + h - 1, 0xFFD9B574);
        int bx = x + 4 + (int) ((now / 130) % Math.max(1, w - 18));                   // sailing boat
        sprite(g, bx, sea - 6, BOAT, "WB", new int[]{0xFFFFFFFF, 0xFFB5522E});
    }

    static void drawPanel(GuiGraphicsExtractor g, Font font, int id, int x, int y, Content c, int w, int h, long now) {
        int th = wth[id];
        if (th == 0) bgChristmas(g, x, y, w, h, now);
        else if (th == 1) bgHalloween(g, x, y, w, h, now);
        else bgSummer(g, x, y, w, h, now);
        int[] pal = PAL[th];
        boolean sh = th != 2;
        int tw = font.width(c.title());
        g.text(font, c.title(), x + (w - tw) / 2, y + 4, pal[0], sh);
        g.fill(x + 16, y + 14, x + w - 16, y + 15, (pal[0] & 0xFFFFFF) | 0x66000000);
        int ty = y + 18;
        if (c.big() != null) {
            var m = g.pose();
            m.pushMatrix();
            m.translate(x + (w - font.width(c.big()) * 2f) / 2f, (float) ty);
            m.scale(2f, 2f);
            g.text(font, c.big(), 0, 0, pal[5], sh);
            m.popMatrix();
            ty += 20;
        }
        for (Line ln : c.lines()) {
            int col = switch (ln.kind()) { case 1 -> pal[2]; case 2 -> pal[3]; case 3 -> pal[4]; default -> pal[1]; };
            g.text(font, ln.text(), x + 8, ty, col, sh);
            ty += 11;
        }
    }

    static void drawBtn(GuiGraphicsExtractor g, Font font, Btn b, boolean hover) {
        int base = b.active ? 0xFF2E8B4E : hover ? 0xFFD93A44 : 0xFFB3202A;
        g.fill(b.x - 1, b.y - 1, b.x + b.w + 1, b.y + b.h + 1, 0xFF0E2A1A);
        g.fill(b.x, b.y, b.x + b.w, b.y + b.h, base);
        g.fill(b.x, b.y, b.x + b.w, b.y + 2, 0xCCFFFFFF);
        g.fill(b.x, b.y + b.h - 2, b.x + b.w, b.y + b.h, b.active ? 0xFF1F6137 : 0xFF7A1019);
        String s = b.label.get();
        g.text(font, s, b.x + (b.w - font.width(s)) / 2, b.y + (b.h - 8) / 2 + 1, 0xFFFFFFFF, true);
    }

    static void outline(GuiGraphicsExtractor g, int x, int y, int w, int h, int col) {
        g.fill(x - 1, y - 1, x + w + 1, y, col); g.fill(x - 1, y + h, x + w + 1, y + h + 1, col);
        g.fill(x - 1, y, x, y + h, col); g.fill(x + w, y, x + w + 1, y + h, col);
    }

    /** Editor: drag the HUD windows around and pick their design. */
    static class HudEditScreen extends Screen {
        int grab = -1, offX, offY;
        final List<Btn> btns = new ArrayList<>();

        HudEditScreen() { super(Component.literal("DawnPay HUD")); }

        @Override protected void init() {
            btns.clear();
            int bw = 124, gap = 4, total = 3 * bw + 2 * gap;
            int x0 = (this.width - total) / 2, y0 = this.height - 46;
            for (int i = 0; i < 3; i++) {
                final int id = i;
                btns.add(new Btn(x0 + i * (bw + gap), y0, bw, 18, () -> W_NAMES[id] + ": " + stateName(id), () -> cycleWidget(id)));
            }
            btns.add(new Btn(this.width / 2 - 40, y0 + 22, 80, 18, () -> "Done", this::onClose));
        }

        @Override public void extractRenderState(GuiGraphicsExtractor g, int mx, int my, float delta) {
            super.extractRenderState(g, mx, my, delta);
            long now = System.currentTimeMillis();
            if (grab >= 0) { wx[grab] = mx - offX; wy[grab] = my - offY; }
            for (int id = 0; id < 3; id++) {
                Content c = content(id, true);
                int[] sz = measure(font, c);
                clampWidget(id, sz[0], sz[1], this.width, this.height);
                int x = wx[id], y = wy[id];
                drawPanel(g, font, id, x, y, c, sz[0], sz[1], now);
                if (!wshow[id]) {
                    g.fill(x - 2, y - 2, x + sz[0] + 2, y + sz[1] + 2, 0xB0000000);
                    String hd = "Hidden";
                    g.text(font, hd, x + (sz[0] - font.width(hd)) / 2, y + sz[1] / 2 - 4, 0xFFFFFFFF, true);
                }
                boolean hover = mx >= x && mx < x + sz[0] && my >= y && my < y + sz[1];
                outline(g, x - 2, y - 2, sz[0] + 4, sz[1] + 4, grab == id ? 0xFFFFD34D : hover ? 0xFFFFFFFF : 0x66FFFFFF);
                g.text(font, W_NAMES[id], x, y + sz[1] + 5, 0xFFFFFFFF, true);
            }
            String h1 = "Drag the windows to move them.";
            String h2 = "Click a button to change a window's design - after the last design it gets hidden.";
            g.text(font, h1, (this.width - font.width(h1)) / 2, this.height - 74, 0xFFFFFFFF, true);
            g.text(font, h2, (this.width - font.width(h2)) / 2, this.height - 62, 0xFFB8C7BC, true);
            for (Btn b : btns) drawBtn(g, font, b, b.hit(mx, my));
        }

        @Override public boolean mouseClicked(MouseButtonEvent event, boolean doubled) {
            double mx = event.x(), my = event.y();
            if (grab >= 0) { grab = -1; save(); return true; }            // second click drops the window
            for (Btn b : new ArrayList<>(btns)) if (b.hit(mx, my)) { b.action.run(); return true; }
            for (int id = 2; id >= 0; id--) {
                int[] sz = measure(font, content(id, true));
                if (mx >= wx[id] && mx < wx[id] + sz[0] && my >= wy[id] && my < wy[id] + sz[1]) {
                    grab = id; offX = (int) mx - wx[id]; offY = (int) my - wy[id];
                    return true;
                }
            }
            return super.mouseClicked(event, doubled);
        }

        public boolean mouseReleased(MouseButtonEvent event) {            // letting go of the mouse drops the window
            if (grab >= 0) { grab = -1; save(); return true; }
            return false;
        }

        @Override public void onClose() { grab = -1; save(); super.onClose(); }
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
        if (!(mc.gui.screen() instanceof HudEditScreen)) {
            for (int id = 0; id < 3; id++) {
                if (!wshow[id]) continue;
                Content c = content(id, false);
                if (c == null) continue;
                int[] sz = measure(font, c);
                clampWidget(id, sz[0], sz[1], w, h);
                drawPanel(g, font, id, wx[id], wy[id], c, sz[0], sz[1], now);
            }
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
            if (t > ANIM_MS) {
                animName = null;
                Pay nx = animQueue.poll();
                if (nx != null) startAnim(nx.name(), nx.amount());
            } else drawAnimation(g, font, w, h, t);
        }
    }

    // ===== 3D figure made of textured boxes (skin "Christmas Duck"), waves a sign =====
    static final class Part {
        final int ox, oy, oz, w, h, d;
        int group;                                    // 0 = fixed, 1 = upper arm, 2 = forearm + sign post (bends at the elbow)
        final int[][] front, back, left, right;      // [row][column] as ARGB, 0 = transparent
        Part(int ox, int oy, int oz, int w, int h, int d) {
            this.ox = ox; this.oy = oy; this.oz = oz; this.w = w; this.h = h; this.d = d;
            front = new int[h][w]; back = new int[h][w]; left = new int[h][d]; right = new int[h][d];
        }
    }

    static final String SKIN_B64 =
        "iVBORw0KGgoAAAANSUhEUgAAAEAAAABACAYAAACqaXHeAAAPK0lEQVR42u2aW4wc2V3Gf6fuVX2/TLdnbI/tvXhz2ayzm2VFULICEUUIoShCQu" +
        "ItvAQhCA/wygNCvMEjeSFSIhCJxAurEEVBQUIKKMmKsBsna+/N8foy47n19PStqut26tThoW3Hzq7tsWc34yT7l1rdqqo+dc5X53zn+3//Etwj" +
        "9OwLmgOEqH9RHOT/+rOPaFo9kouv4jea0OoBoK5ewDxxGvEvLx+ofYuHPWwHti/hV32IQxAl2A7m8ZMQjg/cvPHQA+BVoNaCkx8EQzD72psMvn" +
        "QWdq5BIXnxgy39yw3AeACjAeyssfPVNxmNJwBc+tKPwLJ/BWZArQl+APU20+mMUilm4zGGacJ4yMdfHwv9Vftts+Cdjr13AHzjH/d37EGXAIDM" +
        "Of1nv4ZtOwCc/ItPQqvLiydd/bMDvvF7PyDck0EPfRf4VFtjWwsOANhZg2QO/eMwGSO+fumXfBdo9UDmEEUL1rdd0Amo6zvEAUMc9AkfNPZ++y" +
        "tYpoBKDVGpU5gOejxgNg0Rpebkhx6HeAa9Y/DWeVAaeitIYRBdu0IpwV7qo0cDqNSYTaYAOH6VIpdgWiTzCL/ehDyFPEM1uovjm5uHPwOySpsi" +
        "niLcOnJtHdHpgeljGBmq2WE+j7FlweT8WSqnPkCxcRXW1xG9o+SpRnVXUJhoK6AIU1ShcVpdwuEQUQKOgzAcMsNFq4xCCuT2AIBU6cMHQMQjsh" +
        "cuYQiDaTjDdT0AomiOKktOPfUBkjSn5zmE84SyKBAITNtETiJKXVIaBmmWU0jJLIpxvcXSKGSBUiUr/SXCeYxtW3iWTcUQTGYhFdM8fAB2vnyW" +
        "utKAoig11Vv29lqlwiuvX6TTaLBbasaTCaossWwLrUpUWQLQbbcpVUma5XQ7bUzDIMsy3FodVZbESUqtErAz3KPf7RDOYzzPxTD2AYCofxE9+3" +
        "NAv20DEfV/QM++cCAAnv7IE+IwH8A9AcgnfwNrX7vTFvlz6aQ+f/odiVo8eeHA4N1TCNnGLqx+GrbT2z+rn/758cSTF8TP3v/dGPw+dYBe6KXn" +
        "PnPncz8PED619p7cSNxL+akyuB2x5t/dtSN6+nmNDu8y57oHUo530i0Pqjjf22RI1BafhziM93Tw7/T7VwaAX5C471xguvsCjaXfv/Ma1eXdby" +
        "iM+yDSByfZ/XLCfSvBuw3+JnFav/eOx83imwfl6Id/Cdxp8Hc+J97ngPcBeB+A9wF4H4D3AfhlAcBS37rvc9PdF/Z17FAMkXcbhDuJq1sV5r3U" +
        "5kO+BPQv1BJ4mwy79LSvg0YT4Szc2VPf3QEgyzL6/T6bm5t3z9f/6BmNlIuCxniwKG2FY3j8KchzxN//+8EqRX/yvGawDiuPwOYl3G9uAJDn+b" +
        "vjByy1KvQ9Ta/hUmlW8TyPOI4xDIPRaHTvFoe7i+9CLr7T+fUa/zr85NzBH9mVC/DoU5DGcPT0u88BVZVDoUBlVFwbpRT9fh+l1GI8aXr3FmuN" +
        "RRUHFnX9cAydPsQR7A0O3OFkPsePJjDahoZ+D0iw2QLHZ66gksyJ4xjbtnEchzAM791iOIVqE6IJrJwC24dXX148scfPAJcO1OFUKSYv/x/ztK" +
        "Ti7RycA65+YkUDyOkE5dVoVAzsIKAwXdLhkJevhAjTBNNEphmnaot83xIGqVS0ah7GkWPkG+uopRWeqs/hsY/C5Vfgw78OG2+BVye/+hMoJFdC" +
        "E+EG5KMhUhYstxwKpfEcgwITLAuylChRWKag4RUEQQXp18iygraRQLMLzSXm517ih5vA9QJJrODpMyexZEzn21f3xQmGqxI816RadXEtTbUe4B" +
        "QxaucKRhrSDGzqZomRRjha0vIt2ivL+KamvtQhdSrMNzaQGMTDITT65G/8CLQBl16HLKcQJmm1Q9Y/RZIpEgWFVyULWqR5Sd4/QaoMCqXJWyvk" +
        "rRUKpUmxSKQmyRXFYJs0UyALsHzkziZq5TEwDITjLIATBpkdkBb3QYJe4OJVfOwjR5HzGW6nRzWb0z12lFq7QVCrEmhJu1Gl5rtYlBjTHUxLYD" +
        "mLMpbRXrrZoFSK4thjoBZPRVoeFBJlOpRbVxevtZQlwnbQ4QRMc9HG8irlkROU2+voPMM4egIRVBfTtNFhJhft5bZPcuUCencLvXYR27awihzy" +
        "DFto9GQPnWX7B0BU6ujpHmkqsQRYaQirj7O3dg1V72KVOXa7jYznONUqzpnnMHrHUW7lJtvrZE6hr8+4LEZP9sCykUpBIckmI/B8iiyHUqGzhE" +
        "IYoBQoRbl+GTmbUa5dxDhynCJJKHe3IE3RzWUmo4jEbhGGCUkpiJ06a+OCSekiw4hYCWaGT2FaJLOQabn/9waMwnSYCx8rjwmOrpJPxsymIbXT" +
        "H8SyTXSWIWVBvdfDsgwKWZDKErvewEJT77Zpmjmd4yvUdI5odNHTPYqlY+jxHnmWIpodyouvYhxZpeaZtFf6NOa71Jf7GP1jiEoNVIFoLVFur4" +
        "PtoipN8Dzq6RCRjOmbEQExjdUTeNmEx549Q9fJaPsGdaukYyT0ApP6iRNUimj/JHjuCVfXfAtZKDIzoLbUxjMUZjxl7jR4a3OGbwJJTGL51ITE" +
        "FwXYDkmU0D5+BLtaQ8YJaZxy4kSb0q3gCUV+Y8tUktiuY1kW4/UNLKFRQYMkzXFnu4haC6tYXFtoAaZJMhwhKhWqgYMzH+L0VgjHIVWdUl/po6" +
        "UkEh4XXrmM321jOzZhWlJzBU64y+Pn0/2ZosdPLmHNx6j2KsNJxiojcH1kd5VibYMVM8HzbLJml9FgTNMr8EyBsk3ApyhKVCqRmaRwfLJUosoc" +
        "bShEpYncWgfTQk4H5OGUQrsUpkER75KHEVazTiEs/KCBTGKEaYFpUrgBwq3iihh/5TjJ7i7jvZjuR09jjzaYmgGRzKi365g6JxnNkKWFKww8d/" +
        "8pjlVMZ2RLJ4gmczBNcr9OPo+I4z1QBXg+aZ4TZXM8U2MbJrlXIy1NMBJmuyPspqaQBR/7fsTVT5aI1hJSaFb+eR2Aq58syatdtHY5/d85P3om" +
        "p6y2yIUDUUqJRyEVOskQVRc5miJlASrCfnSJZHeHSFnUl5awxztESUa+dBTPUSSjMTJJKHJNfbmHbWRkOgD2twzEGx9wNaaJLBSq1qZZzBCNNj" +
        "qZk+YlYZgiKjV0lpLIEt/UC2CEQWE5/GX7w0ynUxqNxm3fr760xW/97hkGgwH/8ccX+dzXf4PsOjvfel2/30fKhWx2XZfBYIBhGNRqNcIw5J+S" +
        "N/Btk0QqRKVBu9MAx1m84zOZEo5ni90mCim8Kp5McPrLnPn+5f0tgdZ3366mfM8hSXN8oHVDgiYZvu/eSDxwnAXTXnji0XcEAGq89tpr1/MHg3" +
        "PnzrG3t0en07ntutFoRBRFSCkJgoBqdbH1DYdDptMprfNvEU4ndNodCplTAJYBJSbpaI9GrUalVmM2GuEFFfzr/6fb3N8MeP7539EAb755ljAM" +
        "efbZ5wH48Y9fxLZtPvShZwE4f/6HC6UbjgmCgLIsUUrxX6d8SGKUX+X456ek/9pFzmYEvR7mZ68tdsZ/WyaOM4Tt0PzDbba+0kLKggIDr8yQmc" +
        "S+3nFh2eC6xNMZwrT4687TALz22ktIKTlz5uMA/OAH3wHgued+87b+jUaDG+DuawYIwzAOlFGc+0gTyxIUToV4uMcjq00KVWK3OpS7Wyh3UV7P" +
        "3MYCwO0dLNOg8GukqaSSjFDVJpYu0PMIo90DxyHJFTqa8czZB0ugyrLcHwDv6AdUqgjXg6DG0y9PyPOcsiyRUhKG4X3V7+/7/YID1v/1X/2BZj" +
        "SAaxfh2GO4X37xrn7B2/2ApSb940forfSo1DwmkwnT6RTbtgmC4OG3eL777UU22l8Fy7t/Q6TqWDBYh2qVymiTIAgIggCl1HVye8jj+GOwuw5J" +
        "BMONB/EDOqjZhOStC1Qdm+Fwm5WVlQU41eq9DZFDjnkcU2yuE1k1qsW9/QvxQtfUmCYoRWE5PL8CVhBQxDFZ0EL0lhcSNc3J16+gvAo6nJLkCt" +
        "Hs8rHvPLh7exD39wYn/OdR6yZnJIXmMx+ugSHAD5iMJlSOnkCHU/IsYzydU5TQWF6h8623BIBVcQSWbSGlplAFjmdjBw6WlpCHGPYxysuv45gW" +
        "ZqOGjCJEr4etyp9mgA8Y75b17ZkGolpHy3IhkryAPMswGj3ijWvEcmEQGArMaotU3sIBdUsQmBpDaIJ6hYppUDU0GoV/ZBk33MXzHdxPfBqTEu" +
        "eJJ/EqHn6ng7N66tCnfM02sWs1dJ6hohm5vSA+4S8IW/SPEdgWbncZceQ4olK/nQPsZhOdpXiFQtgWzrHjEE5QyqTEwJzPIEtJtrYQrouZzZGT" +
        "MbLfQM+jQwdAWg6FEsSzGDsISC2fCJPBmxcJekewbYs8FaTpZGHCTEaozvJPAZCzCbIE3/dIoinz9YREarxGg3RnDV1tkQVdbAHikSeY//B/yb" +
        "w6jm1RRpNDB6DTqjDa3eNor04az6k3qsgS2ssB83SX+WBA1fdo9frI0ZC07qNu8UuMuBDYjSZJkiIxGUZQdo4RjSbMC5u91KDIcuJzL7O7OWR3" +
        "JpHRnCROGVy8fOgAzCYR1cDHLlIoNKPBCKIJudKMkpLUbEKWEq9dJooLtkbx7UugVxHUCMlWlhgNxhyrG5j5LvKRU4zWt2gdbWNuXkStHqVYu0" +
        "i95WAFLunoGmXgHjoA9ZqPWUpSp4OMdnCm2xShgax10WWBq1LspT5FnJLuRbSX2phpdAsHOA5ZpUaYg9+ooVxIa23mCYhaEznYIrHqzHdniFaX" +
        "cLCJnZekqVx4foccZjZHNDskG9vYjsCpN5G2R7I9QMkCq91mtrVNZlexfI98NkHfIratMAfiEZQlM6nZsmsLJaUUqdSIpeuEoXPitWuoWgszHF" +
        "NYLkXQOHQAwtIm3djGAmRpsrWXIByN6D9Cvn6V4cbwekVphmguUbg2li6AhaCzVr+3Tqk1hhA383zfc5jOIlrO7e7qjQxbFQrTMkmSDPjbQwWg" +
        "+Y2z5GmGaRqYto3h+fiuw95wiJSSVrdHNB1TMQzKsqTaaDEeDuDMk7f7ATfy6SeffOZmvu267s38+6WX/mfRQLVKHMcEQUCWZcw2Pnc4Ze3rSv" +
        "BO/T979nu4rnvTz7h48RV2dnaw7UW9U0op3hU/QE3+9FABeND+3/AL/h+tKpKuX+BviAAAAABJRU5ErkJggg==";

    static final List<Part> MODEL = loadModel();

    static Part grp(Part p, int group) { p.group = group; return p; }

    static List<Part> loadModel() {
        try {
            BufferedImage img = ImageIO.read(new ByteArrayInputStream(Base64.getDecoder().decode(SKIN_B64)));
            List<Part> l = new ArrayList<>();
            //                 image  x   y   z   w  h  d  base-UV  overlay-UV  upside-down
            l.add(skinPart(img, -4, 20, -2, 4, 12, 4, 0, 16, 0, 32, false));            // right leg
            l.add(skinPart(img, 0, 20, -2, 4, 12, 4, 16, 48, 0, 48, false));            // left leg
            l.add(skinPart(img, -7, 8, -2, 3, 12, 4, 40, 16, 40, 32, false));           // right arm (hanging)
            l.add(skinPart(img, -4, 8, -2, 8, 12, 4, 16, 16, 16, 32, false));           // body
            l.add(grp(skinRows(img, 4, 4, -2, 3, 12, 4, 32, 48, 48, 48, true, 6, 6), 1));   // raised arm: upper part (shoulder to elbow)
            l.add(grp(skinRows(img, 4, -2, -2, 3, 12, 4, 32, 48, 48, 48, true, 0, 6), 2));  // raised arm: forearm + hand
            l.add(skinPart(img, -4, 0, -4, 8, 8, 8, 0, 0, 32, 0, false));               // head + hat
            l.add(grp(solidPart(5, -7, -1, 2, 5, 2, 0x7A5C33), 2));                     // sign post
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
        l.add(grp(solidPart(4, 4, -2, 3, 6, 4, 0xE04020), 1));
        l.add(grp(solidPart(4, -2, -2, 3, 6, 4, 0xE04020), 2));
        l.add(solidPart(-4, 0, -4, 8, 8, 8, 0xF0C8A0));
        l.add(solidPart(-4, -3, -4, 8, 3, 8, 0xD8341A));
        l.add(grp(solidPart(5, -7, -1, 2, 5, 2, 0x7A5C33), 2));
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
        return skinRows(img, ox, oy, oz, w, h, d, bu, bv, ou, ov, flip, 0, h);
    }

    /** A box made from rows j0 .. j0+jn-1 of a body part that is hTotal rows tall. */
    static Part skinRows(BufferedImage img, int ox, int oy, int oz, int w, int hTotal, int d,
                         int bu, int bv, int ou, int ov, boolean flip, int j0, int jn) {
        Part p = new Part(ox, oy, oz, w, jn, d);
        for (int j = 0; j < jn; j++) {
            int jj = flip ? hTotal - 1 - (j0 + j) : j0 + j;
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

    /** The second skin layer (hat, jacket ...) lies on top; where it is transparent the base layer shows. */
    static int tex(BufferedImage img, int bu, int bv, int ou, int ov, int w, int d, int face, int i, int j, int k) {
        int c = texel(img, ou, ov, w, d, face, i, j, k);
        if ((c >>> 24) < 128) c = texel(img, bu, bv, w, d, face, i, j, k);
        return (c >>> 24) < 128 ? 0 : c;
    }

    static int texel(BufferedImage img, int u, int v, int w, int d, int face, int i, int j, int k) {
        int x, y;
        if (face == 0)      { x = u + d + i;                   y = v + d + j; }   // front
        else if (face == 1) { x = u + d + w + d + (w - 1 - i); y = v + d + j; }   // back
        else if (face == 2) { x = u + d + w + k;               y = v + d + j; }   // side (large x)
        else                { x = u + (d - 1 - k);             y = v + d + j; }   // side (small x)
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

    static void pushGroup(GuiGraphicsExtractor g, int group, float spx, float spy, float epx, float epy, double phi1, double phi2) {
        var m = g.pose();
        m.pushMatrix();
        if (group >= 1) { m.translate(spx, spy); m.rotate((float) phi1); m.translate(-spx, -spy); }   // swing at the shoulder
        if (group == 2) { m.translate(epx, epy); m.rotate((float) phi2); m.translate(-epx, -epy); }   // bend at the elbow
    }

    static void drawFigure(GuiGraphicsExtractor g, float cx, float feetY, double ang, float S, double phi1, double phi2, Runnable sign) {
        double ca = Math.cos(ang), sa = Math.sin(ang);
        float spx = (float) (cx + 5.5 * ca * S), spy = feetY + (10 - 32) * S;     // shoulder
        float epx = spx, epy = feetY + (4 - 32) * S;                                // elbow
        List<Part> order = new ArrayList<>(MODEL);
        order.sort((a, b) -> Double.compare(depthOf(b, sa, ca), depthOf(a, sa, ca)));   // back to front (stable)
        for (Part p : order) {
            pushGroup(g, p.group, spx, spy, epx, epy, phi1, phi2);
            // vertical faces stay rectangles when turning -> clean edges, no gaps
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
            if (p.group == 1) {                                  // sleeve patch so the elbow bend has no gap
                int c = face[0][p.w / 2];
                if ((c >>> 24) >= 128) g.fill((int) (epx - 1.5f * S), (int) (epy - S), (int) (epx + 1.5f * S), (int) (epy + S), shade(c, 1.0f));
            }
            g.pose().popMatrix();
        }
        if (sign != null) {                                       // the sign bends with the forearm
            pushGroup(g, 2, spx, spy, epx, epy, phi1, phi2);
            sign.run();
            g.pose().popMatrix();
        }
    }

    /** Standing oak sign. Drawn at the top of the sign post. */
    static void drawSign(GuiGraphicsExtractor g, Font font, float cx, float feetY, double ang, float S) {
        String name = animName, amt = fmt(animAmount);
        int sw = Math.max(84, Math.max(font.width(name), font.width(amt)) + 16);
        int sh = Math.max(40, sw / 2);
        int sx = (int) (cx + 6 * Math.cos(ang) * S) - sw / 2;
        int sy = (int) (feetY + (-7 - 32) * S) - sh;
        g.fill(sx + 2, sy + 3, sx + sw + 4, sy + sh + 3, 0x55000000);           // shadow
        g.fill(sx - 2, sy - 2, sx + sw + 2, sy + sh + 2, 0xFF5E4527);           // dark oak outline
        g.fill(sx, sy, sx + sw, sy + sh, 0xFFB8945F);                           // oak planks
        for (int ly = sy + sh / 4; ly < sy + sh - 2; ly += sh / 4) g.fill(sx, ly, sx + sw, ly + 1, 0x30000000);   // plank lines
        g.fill(sx, sy, sx + sw, sy + 1, 0x40FFFFFF);                            // light top edge
        g.fill(sx, sy + sh - 2, sx + sw, sy + sh, 0xFFA07C4C);                  // darker bottom edge
        g.text(font, name, sx + (sw - font.width(name)) / 2, sy + sh / 2 - 10, 0xFF000000, false);
        g.text(font, amt, sx + (sw - font.width(amt)) / 2, sy + sh / 2 + 2, 0xFF000000, false);
    }

    static void drawAnimation(GuiGraphicsExtractor g, Font font, int w, int h, long t) {
        float in = Math.min(1f, t / 500f), out = t > ANIM_MS - 500 ? (ANIM_MS - t) / 500f : 1f;
        float k = Math.min(in, out);
        float ease = 1f - (float) Math.pow(1 - k, 3);

        // snow
        for (int i = 0; i < 40; i++) {
            float sx = ((i * 97) % Math.max(1, w)) + (float) Math.sin(t / 500.0 + i) * 8;
            float sy = ((t / 14f) + i * 53) % Math.max(1, h);
            g.fill((int) sx, (int) sy, (int) sx + 2, (int) sy + 2, ((int) (150 * k) << 24) | 0xFFFFFF);
        }

        final float S = 2.5f;                                // size of one skin pixel on screen (smaller = smaller figure)
        final float cx = w / 2f, feetY = 162 - (1 - ease) * 240f;   // slides down from the top
        final double ang = Math.sin(t / 900.0) * 0.3;
        double wv = t / 260.0;
        double phi1 = Math.sin(wv) * 0.12;                   // arm swings a little at the shoulder
        double phi2 = Math.sin(wv + 0.9) * 0.5;              // forearm waves at the elbow
        drawFigure(g, cx, feetY, ang, S, phi1, phi2, () -> drawSign(g, font, cx, feetY, ang, S));
    }

    // ===== Helpers =====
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
        Arrays.fill(wth, seasonTheme());
        try {
            if (!Files.exists(FILE)) return;
            JsonObject o = JsonParser.parseString(Files.readString(FILE)).getAsJsonObject();
            if (o.has("baseline")) baseline = o.get("baseline").getAsLong();
            if (o.has("date")) baselineDate = o.get("date").getAsString();
            // older versions stored 100M as default; only trust the stored value from config version 2 on
            if (o.has("v") && o.get("v").getAsInt() >= CONFIG_VERSION && o.has("min")) minAnim = o.get("min").getAsLong();
            if (o.has("streak")) winstreak = o.get("streak").getAsInt();
            if (o.has("best")) bestStreak = o.get("best").getAsInt();
            readInts(o, "wx", wx); readInts(o, "wy", wy); readInts(o, "wth", wth);
            int[] ws = {1, 1, 1}; readInts(o, "ws", ws);
            for (int i = 0; i < 3; i++) { wshow[i] = ws[i] != 0; wth[i] = Math.max(0, Math.min(THEMES.length - 1, wth[i])); }
        } catch (Exception ignored) {}
    }

    static void readInts(JsonObject o, String key, int[] arr) {
        if (!o.has(key)) return;
        JsonArray a = o.getAsJsonArray(key);
        for (int i = 0; i < arr.length && i < a.size(); i++) arr[i] = a.get(i).getAsInt();
    }

    static JsonArray ints(int[] arr) {
        JsonArray a = new JsonArray();
        for (int v : arr) a.add(v);
        return a;
    }

    static void save() {
        try {
            JsonObject o = new JsonObject();
            o.addProperty("v", CONFIG_VERSION);
            o.addProperty("baseline", baseline); o.addProperty("date", baselineDate); o.addProperty("min", minAnim);
            o.addProperty("streak", winstreak); o.addProperty("best", bestStreak);
            o.add("wx", ints(wx)); o.add("wy", ints(wy)); o.add("wth", ints(wth));
            o.add("ws", ints(new int[]{wshow[0] ? 1 : 0, wshow[1] ? 1 : 0, wshow[2] ? 1 : 0}));
            Files.writeString(FILE, o.toString());
        } catch (Exception ignored) {}
    }
}
