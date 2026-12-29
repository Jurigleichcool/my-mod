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
import net.fabricmc.fabric.api.client.message.v1.ClientSendMessageEvents;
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
    // 5 animation levels. tierMin[i] = smallest payment that triggers level i (change in menu tab "Anims" or /dawnpay min <amount>)
    static final long[] tierMin = {1L, 1_000_000L, 10_000_000L, 100_000_000L, 1_000_000_000L, 10_000_000_000L, 10_000_000_000_000L};
    static final String[] TIER_NAMES = {"Wave", "Party", "Fireworks", "INSANE", "BILLIONAIRE", "BLACK HOLE", "BIG BANG"};
    static final long[] TIER_MS = {5000, 6500, 8000, 10000, 13000, 17000, 19000};
    static final long[] TIER_PREVIEW = {5_000L, 2_500_000L, 25_000_000L, 250_000_000L, 2_500_000_000L, 25_000_000_000L, 25_000_000_000_000L};
    static long animMs = 5000;
    static int animTier = 0;
    static long animSoundNext = 0;
    static int menuTheme = 0;
    static final int CONFIG_VERSION = 3;
    static final Pattern PAY = Pattern.compile("(?i)(\\S{1,24})\\s+(?:paid|payed|sent)\\s+you\\s+\\$?\\s*([\\d.,]+\\s?[KMBT]?)");
    static final Pattern PAY2 = Pattern.compile("(?i)you\\s+(?:have\\s+)?received\\s+\\$?\\s*([\\d.,]+\\s?[KMBT]?)\\s+from\\s+(\\S{1,24})");
    static final Pattern OUT1 = Pattern.compile("(?i)\\byou\\s+(?:paid|payed|sent)\\s+(\\S{1,24})\\s+\\$?\\s*([\\d.,]+\\s?[KMBT]?)");
    static final Pattern OUT2 = Pattern.compile("(?i)\\byou\\s+(?:paid|payed|sent)\\s+\\$?\\s*([\\d.,]+\\s?[KMBT]?)\\s+to\\s+(\\S{1,24})");
    static final Pattern[] WHISPER = {
        Pattern.compile("(?i)^\\[?\\s*(\\w{3,16})\\s*(?:->|\u2192|\u279c|\u27a1|\u00bb|>)\\s*(?:me|you)\\s*\\]?\\s*:?\\s*(.*)$"),
        Pattern.compile("(?i)^(\\w{3,16})\\s+(?:whispers(?:\\s+to\\s+you)?|messages\\s+you|tells\\s+you)\\s*:?\\s*(.*)$"),
        Pattern.compile("(?i)^(?:msg\\s+)?(?:from|\\[from\\])\\s+(\\w{3,16})\\s*[:\u00bb>-]\\s*(.*)$")};
    static final Pattern PUBCHAT = Pattern.compile("(?i)^(?:\\[[^\\]]*\\]\\s*)*<?(\\w{3,16})>?\\s*[:\u00bb>]\\s*!?boost\\b");
    static final Pattern MONEY = Pattern.compile("(?i)money\\D{0,6}([\\d.,]+\\s?[KMBT]?)");
    static final Pattern NUM_LINE = Pattern.compile("(?i)^[^\\p{L}\\d]*(\\d[\\d.,]*\\s?[KMBT]?)\\s*$");
    static final long[] PRESETS = {1L, 10_000L, 100_000L, 500_000L, 1_000_000L, 5_000_000L, 10_000_000L, 25_000_000L, 50_000_000L, 100_000_000L, 250_000_000L, 500_000_000L, 1_000_000_000L, 2_500_000_000L, 5_000_000_000L, 10_000_000_000L, 25_000_000_000L, 50_000_000_000L, 100_000_000_000L, 500_000_000_000L, 1_000_000_000_000L, 5_000_000_000_000L, 10_000_000_000_000L, 100_000_000_000_000L};

    static final Path FILE = FabricLoader.getInstance().getConfigDir().resolve("dawnpay.json");

    // ===== State =====
    static long baseline = -1, current = -1;
    static String baselineDate = "";
    static long sessionBase = -1, sessionStart = 0;
    static int winstreak = 0, bestStreak = 0;
    static int openMenuTab = -1;
    // payment-based profit accounting (the scoreboard balance is abbreviated, so small payments would be invisible)
    static long payToday = 0, payAcc = 0, paySess = 0, paySessAcc = 0, unexpl = 0, unexplTime = 0;

    record Toast(String text, long start) {}
    record Pay(String name, long amount, int tier) {}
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
        if (twOn && !twChannel.isEmpty()) twStart(twChannel);
        sessionStart = System.currentTimeMillis();
        KeyMapping.Category cat = KeyMapping.Category.register(Identifier.fromNamespaceAndPath("dawnpay", "main"));
        ahKey = KeyMappingHelper.registerKeyMapping(new KeyMapping("Open auction house (/ah)", InputConstants.Type.KEYSYM, 75 /* K */, cat));
        menuKey = KeyMappingHelper.registerKeyMapping(new KeyMapping("Open DawnPay menu", InputConstants.Type.KEYSYM, 77 /* M */, cat));

        ClientReceiveMessageEvents.GAME.register((msg, overlay) -> {
            try { onGameMessage(msg.getString()); } catch (Throwable t) { errCount++; }
        });

        ClientSendMessageEvents.ALLOW_COMMAND.register(cmd -> {
            try { return allowCommand(cmd); } catch (Throwable t) { return true; }
        });

        ClientTickEvents.END_CLIENT_TICK.register(mc0 -> {
            try { tick(mc0); } catch (Throwable t) { errCount++; }
        });

        ClientCommandRegistrationCallback.EVENT.register((dispatcher, ctx) -> {
            dispatcher.register(ClientCommands.literal("dawnpay")
                .then(ClientCommands.literal("test")
                    .then(ClientCommands.argument("name", StringArgumentType.word())
                        .executes(c -> { testAnimation(StringArgumentType.getString(c, "name"), 1_234_567L); return 1; })
                        .then(ClientCommands.argument("amount", StringArgumentType.word())
                            .executes(c -> {
                                long v = parse(StringArgumentType.getString(c, "amount"));
                                testAnimation(StringArgumentType.getString(c, "name"), v > 0 ? v : 1_234_567L);
                                return 1;
                            }))))
                .then(ClientCommands.literal("tier")
                    .then(ClientCommands.argument("level", IntegerArgumentType.integer(1, 7))
                        .then(ClientCommands.argument("amount", StringArgumentType.word())
                            .executes(c -> {
                                int lv = IntegerArgumentType.getInteger(c, "level") - 1;
                                long v = parse(StringArgumentType.getString(c, "amount"));
                                if (v <= 0) return fb(c, "Invalid amount. Example: /dawnpay tier 6 10B");
                                tierMin[lv] = v; normTiers(lv); save();
                                return fb(c, "Level " + (lv + 1) + " (" + TIER_NAMES[lv] + ") now starts at " + fmt(tierMin[lv]));
                            }))))
                .then(ClientCommands.literal("goal").then(ClientCommands.argument("amount", StringArgumentType.word()).executes(c -> {
                    String a = StringArgumentType.getString(c, "amount");
                    goalAmt = a.equalsIgnoreCase("off") ? 0 : parse(a); save();
                    return fb(c, goalAmt <= 0 ? "Daily goal off." : "Daily goal: " + fmt(goalAmt)); })))
                .then(ClientCommands.literal("paymax").then(ClientCommands.argument("amount", StringArgumentType.word()).executes(c -> {
                    String a = StringArgumentType.getString(c, "amount");
                    payMax = a.equalsIgnoreCase("off") ? 0 : parse(a); save();
                    return fb(c, payMax <= 0 ? "Pay limit off." : "You must confirm every /pay above " + fmt(payMax)); })))
                .then(ClientCommands.literal("help").executes(c -> {
                    fb(c, "M = menu, K = /ah.  /profit [reset|add|sub]  /giveaway [start|stop|draw|test|mode|twitch]");
                    fb(c, "/dawnpay test <name> [amount] | tier <1-7> <amount> | min <amount> | goal <amount|off> | paymax <amount|off> | hud | debug");
                    return 1; }))
                .then(ClientCommands.literal("debug").executes(c -> {
                    fb(c, "errors=" + errCount + "/" + renderErrors + (renderOff ? " (effects disabled)" : "") + "  balance=" + (current < 0 ? "unknown" : fmt(current)) + "  baseline=" + (baseline < 0 ? "?" : fmt(baseline)) + "  profitToday=" + signed(profitToday));
                    for (String r : recentChat) fb(c, "chat: " + r);
                    return 1; }))
                .then(ClientCommands.literal("menu").executes(c -> { openMenuTab = 0; return 1; }))
                .then(ClientCommands.literal("hud").executes(c -> { openMenuTab = -2; return 1; }))
                .then(ClientCommands.literal("min")
                    .executes(c -> fb(c, "Animation for payments of at least " + fmt(tierMin[0])))
                    .then(ClientCommands.argument("amount", StringArgumentType.word())
                        .executes(c -> {
                            long v = parse(StringArgumentType.getString(c, "amount"));
                            if (v <= 0) return fb(c, "Invalid amount. Example: /dawnpay min 10M");
                            tierMin[0] = v; normTiers(0); save();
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

            dispatcher.register(ClientCommands.literal("profit")
                .executes(c -> fb(c, "Profit today: " + signed(profitToday) + "   session: " + signed(profitSess) + "   (/profit reset | add <amount> | sub <amount>)"))
                .then(ClientCommands.literal("reset").executes(c -> { resetProfit(); return fb(c, "Profit reset to 0."); }))
                .then(ClientCommands.literal("add").then(ClientCommands.argument("amount", StringArgumentType.word()).executes(c -> {
                    long v = parse(StringArgumentType.getString(c, "amount")); profitToday += v; profitSess += v; save();
                    return fb(c, "Profit today: " + signed(profitToday)); })))
                .then(ClientCommands.literal("sub").then(ClientCommands.argument("amount", StringArgumentType.word()).executes(c -> {
                    long v = parse(StringArgumentType.getString(c, "amount")); profitToday -= v; profitSess -= v; save();
                    return fb(c, "Profit today: " + signed(profitToday)); }))));

            dispatcher.register(ClientCommands.literal("giveaway")
                .executes(c -> { openMenuTab = 1; return 1; })
                .then(ClientCommands.literal("start")
                    .executes(c -> { startGiveawayHeld(); return fb(c, "Giveaway started: " + gwPrize); })
                    .then(ClientCommands.argument("prize", StringArgumentType.greedyString())
                        .executes(c -> { startGiveaway(StringArgumentType.getString(c, "prize")); return fb(c, "Giveaway started: " + gwPrize); })))
                .then(ClientCommands.literal("stop").executes(c -> { gwActive = false; return fb(c, "Giveaway cancelled."); }))
                .then(ClientCommands.literal("test").executes(c -> { testGiveaway(); return 1; }))
                .then(ClientCommands.literal("mode").then(ClientCommands.argument("mode", StringArgumentType.word()).executes(c -> {
                    String m = StringArgumentType.getString(c, "mode").toLowerCase();
                    gwMode = gwModeByName(m); save();
                    return fb(c, "Giveaway animation: " + GW_MODES[gwMode] + "   (slot | coinflip | royale | horse | boat | rocket | duck | tug | wheel | balloon | meteor | tnt | car | snail | elytra | creeper | lava | chess | chat)"); })))
                .then(ClientCommands.literal("twitch")
                    .then(ClientCommands.literal("off").executes(c -> { twStop(); save(); return fb(c, "Twitch chat disconnected."); }))
                    .then(ClientCommands.argument("channel", StringArgumentType.word()).executes(c -> {
                        twStart(StringArgumentType.getString(c, "channel")); save();
                        return fb(c, "Connecting to Twitch chat #" + twChannel + " - viewers type !join or !join <minecraft name>"); })))
                .then(ClientCommands.literal("draw").executes(c -> { if (gwActive) finishGiveaway(); return fb(c, "Drawing the winner..."); }))
                .then(ClientCommands.literal("enter").then(ClientCommands.argument("name", StringArgumentType.word())
                    .executes(c -> { gwEnter(StringArgumentType.getString(c, "name")); return 1; }))));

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

        HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("dawnpay", "hud"), (g, delta) -> {
            if (renderOff) return;
            try { render(g); } catch (Throwable t) {
                renderErrors++;
                animName = null; slotActive = false; animQueue.clear();
                if (renderErrors <= 3) info("DawnPay render error: " + t.getClass().getSimpleName());
                if (renderErrors > 15) renderOff = true;
            }
        });
    }

    static int fb(CommandContext<FabricClientCommandSource> c, String t) { c.getSource().sendFeedback(Component.literal(t)); return 1; }
    static void info(String t) { toasts.add(new Toast(t, System.currentTimeMillis())); }

    // ===== Payments =====
    static void onPay(String from, long amount) {
        skinRequest(from);
        info("+" + fmt(amount) + " from " + from);
        LocalTime lt = LocalTime.now();
        history.addFirst(String.format("%02d:%02d  %s  +%s", lt.getHour(), lt.getMinute(), from, fmt(amount)));
        while (history.size() > 20) history.removeLast();
        play(SimpleSoundInstance.forUI(SoundEvents.EXPERIENCE_ORB_PICKUP, 1.2f));
        if (aucActive) bids.merge(from, amount, Long::sum);
        // profit accounting: part of the payment may already be visible in the balance
        long now = System.currentTimeMillis();
        long u = (now - unexplTime < 5000) ? Math.min(amount, unexpl) : 0;
        unexpl -= u;
        profitToday += amount - u; profitSess += amount - u;
        payToday += amount; payAcc += u;
        paySess += amount; paySessAcc += u;
        payerToday.merge(from, amount, Long::sum);
        statCount++;
        if (amount > statBiggest) { statBiggest = amount; statBiggestFrom = from; }
        if (animOn && amount >= tierMin[0]) queueAnim(from, amount);
    }

    static long profitToday = 0, profitSess = 0, pendOut = 0, unexplOut = 0, unexplOutTime = 0;
    static final ArrayDeque<String> recentChat = new ArrayDeque<>();

    // Giveaway
    static final Random RNG = new Random();
    static boolean gwActive = false, gwAuto = false;
    static String gwPrize = "Mystery prize", gwLast = "";
    static int gwMinutes = 5;
    static long gwEnd = 0;
    static final LinkedHashSet<String> gwEntrants = new LinkedHashSet<>();
    static final ArrayDeque<String> gwHistory = new ArrayDeque<>();
    static long slotTotal = 10000, slotRoll = 5800;
    static int gwMode = 0, slotMode = 0;
    static final String[] GW_MODES = {"Slot machine", "Coinflip", "Battle royale", "Horse race", "Boat race", "Rocket race", "Duck race", "Tug of war", "Fortune wheel", "Balloon pop", "Meteor rain", "TNT blast", "Car race", "Snail race", "Elytra race", "Creeper blast", "Lava floor", "Chess duel", "Chat race"};
    static final String[] GW_DESC = {
        "A slot machine rolls through all names.",
        "Knockout bracket, 1 vs 1 coin flips.",
        "Everybody fights, last one alive wins.",
        "Up to 8 horses sprint to the finish.",
        "Sailboats race across the water.",
        "Rockets blast to the finish line.",
        "Rubber ducks paddle to the finish.",
        "Knockout bracket, 1 vs 1 rope pulls.",
        "Spin the wheel, the pointer picks.",
        "Balloons pop one by one, last one wins.",
        "Meteors crash down, last name stands.",
        "TNT blocks blow up, last one survives.",
        "Cars race along the road.",
        "Snails crawl, slowly but surely.",
        "Elytra gliders fly to the finish.",
        "Creepers hiss and blow up, one stays.",
        "Lava rises, the last name survives.",
        "Chess tournament: half advance each round.",
        "LIVE: chat spams !boost, first to the end wins."};
    static final String[] RACE_TITLES = {"HORSE RACE", "BOAT RACE", "ROCKET RACE", "DUCK RACE", "CAR RACE", "SNAIL RACE", "ELYTRA RACE"};
    static boolean isElimMode(int m) { return m == 2 || (m >= 9 && m <= 11) || m == 15 || m == 16; }
    static boolean isRaceMode(int m) { return (m >= 3 && m <= 6) || (m >= 12 && m <= 14); }
    static int gwModeByName(String m) {
        m = m.toLowerCase();
        String[] keys = {"slot", "coin", "roy", "hor", "boa", "roc", "duc", "tug", "whe", "bal", "met", "tnt", "car", "sna", "ely", "cre", "lav", "che", "cha"};
        for (int i = 0; i < keys.length; i++) if (m.startsWith(keys[i])) return i;
        if (m.startsWith("bat")) return 2;
        if (m.startsWith("for")) return 8;
        return 0;
    }
    static final List<String[]> cfMatches = new ArrayList<>();
    static long[] cfStart = new long[0], cfDur = new long[0];
    static final List<String> brVictims = new ArrayList<>(), brKillers = new ArrayList<>();
    static final Map<String, Integer> brIndex = new HashMap<>();
    static long[] brTime = new long[0];
    // Twitch chat (anonymous read-only connection; viewers type: !join  or  !join <minecraft name>)
    static volatile boolean twRun = false;
    static boolean twOn = false;
    static String twChannel = "";
    static volatile String twStatus = "Off";
    static volatile java.net.Socket twSock = null;
    static final java.util.concurrent.ConcurrentLinkedQueue<String[]> twQueue = new java.util.concurrent.ConcurrentLinkedQueue<>();
    static final Set<String> twJoined = new HashSet<>();
    static boolean slotActive = false, slotLanded = false;
    static long slotStart = 0;
    static List<String> slotNames = new ArrayList<>();
    static int slotWinIdx = 0, slotLastIdx = -1;
    static String slotWinner = "", slotPrize = "";

    static int errCount = 0, renderErrors = 0;
    static boolean renderOff = false, animOn = true, soundOn = true;

    static void onGameMessage(String text) {
        String who, amt;
        Matcher m = PAY.matcher(text);
        if (m.find()) { who = m.group(1); amt = m.group(2); }
        else {
            m = PAY2.matcher(text);
            if (!m.find()) { handleOther(text); return; }
            who = m.group(2); amt = m.group(1);
        }
        long now = System.currentTimeMillis();
        if (text.equals(lastMsg) && now - lastMsgTime < 1500) return;   // ignore duplicates (e.g. action bar)
        lastMsg = text; lastMsgTime = now;
        onPay(who, parse(amt));
    }

    static String pendingWin = null;

    static void announceWinner() {
        String win = pendingWin;
        pendingWin = null;
        if (win == null) return;
        gwLast = win + " won " + slotPrize;
        gwHistory.addFirst(win + " - " + slotPrize);
        while (gwHistory.size() > 8) gwHistory.removeLast();
        info("Giveaway winner: " + win);
    }

    // ===== pay limit: /pay above the limit needs a second confirmation page =====
    static long payMax = 0;
    static boolean payBypass = false;
    static String[] pendingPay = null;
    static final Pattern PAYCMD = Pattern.compile("(?i)^\\s*pay\\s+(\\S+)\\s+(\\S+)");
    static final long[] PAYMAX_STEPS = {0L, 1_000_000L, 10_000_000L, 50_000_000L, 100_000_000L, 500_000_000L, 1_000_000_000L, 5_000_000_000L, 10_000_000_000L, 50_000_000_000L, 100_000_000_000L, 1_000_000_000_000L, 10_000_000_000_000L};

    static boolean allowCommand(String cmd) {
        if (payBypass || payMax <= 0) return true;
        Matcher m = PAYCMD.matcher(cmd);
        if (!m.find()) return true;
        long amt;
        try { amt = parse(m.group(2)); } catch (Exception e) { return true; }
        if (amt <= payMax) return true;
        pendingPay = new String[]{cmd, m.group(1), String.valueOf(amt)};
        return false;
    }

    static class ConfirmPayScreen extends Screen {
        static final int PW = 270, PH = 130;
        final String cmd, to; final long amount; final long opened = System.currentTimeMillis();
        final List<Btn> btns = new ArrayList<>();
        int px, py;

        ConfirmPayScreen(String cmd, String to, long amount) { super(Component.literal("Confirm payment")); this.cmd = cmd; this.to = to; this.amount = amount; }

        boolean ready() { return System.currentTimeMillis() - opened >= 900; }

        @Override protected void init() {
            px = (this.width - PW) / 2; py = (this.height - PH) / 2;
            btns.clear();
            btns.add(new Btn(px + 14, py + PH - 30, 116, 20, () -> ready() ? "Yes, pay" : "Wait...", this::confirm));
            btns.add(new Btn(px + PW - 130, py + PH - 30, 116, 20, () -> "Cancel", this::onClose));
        }

        void confirm() {
            if (!ready()) return;
            Minecraft mc = Minecraft.getInstance();
            if (mc.player != null) {
                payBypass = true;
                try { mc.player.connection.sendCommand(cmd); } finally { payBypass = false; }
            }
            onClose();
        }

        @Override public void extractRenderState(GuiGraphicsExtractor g, int mx, int my, float delta) {
            super.extractRenderState(g, mx, my, delta);
            rrect(g, px - 2, py - 2, PW + 4, PH + 4, 11, argb(0.45f, 0xFF4040));
            rrect(g, px, py, PW, PH, 9, argb(0.82f, 0x0B0C10));
            bigText(g, font, "CONFIRM PAYMENT", px + PW / 2f, py + 9, 1.5f, 0xFFFF8A8A);
            face(g, to, px + 38, py + 56, 30);
            String amt = "$" + fmt(amount);
            bigText(g, font, amt, px + PW / 2f + 24f, py + 34, fit(font, amt, 2.4f, PW * 0.58f), 0xFFFFD34D);
            String t2 = "to " + trunc(to, 16);
            g.text(font, t2, (int) (px + PW / 2f + 24f - font.width(t2) / 2f), py + 62, 0xFFFFFFFF, true);
            String t3 = "Above your limit of " + fmt(payMax) + " - really pay?";
            g.text(font, t3, px + (PW - font.width(t3)) / 2, py + 84, 0xFFB0B0B0, true);
            btns.get(0).active = ready();
            for (Btn b : btns) drawBtn(g, font, b, b.hit(mx, my), menuTheme);
        }

        @Override public boolean mouseClicked(MouseButtonEvent event, boolean doubled) {
            for (Btn b : new ArrayList<>(btns)) if (b.hit(event.x(), event.y())) { b.press = System.currentTimeMillis(); clickSound(); b.action.run(); return true; }
            return super.mouseClicked(event, doubled);
        }
    }

    static void tick(Minecraft mc) {
        if (pendingPay != null && mc.player != null && mc.gui.screen() == null) {
            String[] p = pendingPay;
            pendingPay = null;
            info("Payment stopped - confirm it!");
            mc.gui.setScreen(new ConfirmPayScreen(p[0], p[1], Long.parseLong(p[2])));
        }
        if (pendingWin != null && (!slotActive || System.currentTimeMillis() - slotStart >= slotRoll)) announceWinner();
        if (mc.level != null && mc.player != null && mc.player.tickCount % 20 == 0) readScoreboard(mc);
        if (aucActive && System.currentTimeMillis() >= aucEnd) finishAuction();
        twDrain();
        liveTick();
        runSounds();
        if (gwActive && System.currentTimeMillis() >= gwEnd) finishGiveaway();
        while (ahKey.consumeClick()) if (mc.player != null) mc.player.connection.sendCommand("ah");
        while (menuKey.consumeClick()) if (mc.player != null && mc.gui.screen() == null) openMenuTab = 0;
        if (openMenuTab != -1 && mc.player != null && mc.gui.screen() == null) {
            int tab = openMenuTab; openMenuTab = -1;
            mc.gui.setScreen(tab == -2 ? new HudEditScreen() : new MenuScreen(tab));
        }
    }

    static final List<double[]> sndQ = new ArrayList<>();

    /** A satisfying two-note click: a short low tick and a bright note right after it. */
    static void clickSound() {
        play(SimpleSoundInstance.forUI(SoundEvents.EXPERIENCE_ORB_PICKUP, 1.35f));
        sndQ.add(new double[]{System.currentTimeMillis() + 65, 2.0});
    }

    static void runSounds() {
        if (sndQ.isEmpty()) return;
        long now = System.currentTimeMillis();
        for (java.util.Iterator<double[]> it = sndQ.iterator(); it.hasNext(); ) {
            double[] q = it.next();
            if (now >= q[0]) { it.remove(); play(SimpleSoundInstance.forUI(SoundEvents.EXPERIENCE_ORB_PICKUP, (float) q[1])); }
        }
    }

    static void play(SimpleSoundInstance si) {
        if (soundOn) Minecraft.getInstance().getSoundManager().play(si);
    }

    static final Map<String, Long> payerToday = new LinkedHashMap<>();
    static long statCount = 0, statBiggest = 0, goalAmt = 0;
    static String statBiggestFrom = "";
    static final long[] GOAL_STEPS = {0L, 1_000_000L, 5_000_000L, 10_000_000L, 25_000_000L, 50_000_000L, 100_000_000L, 250_000_000L, 500_000_000L, 1_000_000_000L, 5_000_000_000L, 10_000_000_000L};

    static void resetStats() { payerToday.clear(); statCount = 0; statBiggest = 0; statBiggestFrom = ""; }

    static long stepLong(long[] a, long v, int dir) {
        int idx = 0;
        for (int i = 0; i < a.length; i++) if (a[i] <= v) idx = i;
        idx = Math.max(0, Math.min(a.length - 1, idx + dir));
        return a[idx];
    }

    static void noteChat(String t) {
        recentChat.addFirst(t.length() > 90 ? t.substring(0, 90) : t);
        while (recentChat.size() > 6) recentChat.removeLast();
    }

    static void resetProfit() {
        profitToday = 0; profitSess = 0; payToday = 0; payAcc = 0; paySess = 0; paySessAcc = 0;
        pendOut = 0; unexpl = 0; unexplOut = 0; resetStats();
        if (current >= 0) { baseline = current; baselineDate = LocalDate.now().toString(); sessionBase = current; }
        sessionStart = System.currentTimeMillis();
        save();
    }

    static void onSpend(long amount) {
        info("-" + fmt(amount) + " paid");
        long now = System.currentTimeMillis();
        long u = (now - unexplOutTime < 5000) ? Math.min(amount, unexplOut) : 0;
        unexplOut -= u;
        profitToday -= amount - u; profitSess -= amount - u;
        pendOut += amount - u;
        save();
    }

    static void handleOther(String text) {
        noteChat(text);
        long now = System.currentTimeMillis();
        boolean dup = text.equals(lastMsg) && now - lastMsgTime < 1500;
        Matcher o = OUT1.matcher(text);
        if (o.find()) { if (!dup) { lastMsg = text; lastMsgTime = now; onSpend(parse(o.group(2))); } return; }
        o = OUT2.matcher(text);
        if (o.find()) { if (!dup) { lastMsg = text; lastMsgTime = now; onSpend(parse(o.group(1))); } return; }
        if (liveActive) {
            for (Pattern p : WHISPER) {
                Matcher w = p.matcher(text.trim());
                if (w.find() && w.group(2).toLowerCase().contains("boost")) { liveBoost(w.group(1)); return; }
            }
            Matcher pm = PUBCHAT.matcher(text.trim());
            if (pm.find()) { liveBoost(pm.group(1)); return; }
        }
        if (gwActive) {
            for (Pattern p : WHISPER) {
                Matcher w = p.matcher(text.trim());
                if (w.find()) { gwEnter(w.group(1)); return; }
            }
        }
    }

    static void startGiveaway(String prize) {
        gwPrize = (prize == null || prize.isBlank()) ? "Mystery prize" : prize;
        gwEntrants.clear(); twJoined.clear(); twNameOf.clear(); liveBots = false; gwActive = true;
        gwEnd = System.currentTimeMillis() + gwMinutes * 60_000L;
        info("Giveaway started: " + gwPrize);
    }

    static void startGiveawayHeld() {
        Minecraft mc = Minecraft.getInstance();
        String p = null;
        if (mc.player != null) {
            var st = mc.player.getMainHandItem();
            if (!st.isEmpty()) p = st.getHoverName().getString() + (st.getCount() > 1 ? " x" + st.getCount() : "");
        }
        startGiveaway(p == null ? gwPrize : p);
    }

    static boolean gwEnter(String name) {
        Minecraft mc = Minecraft.getInstance();
        String me = mc.player == null ? "" : mc.player.getName().getString();
        if (name.equalsIgnoreCase(me) || name.equalsIgnoreCase("you") || name.equalsIgnoreCase("me")) return false;
        for (String e : gwEntrants) if (e.equalsIgnoreCase(name)) return false;
        gwEntrants.add(name);
        skinRequest(name);
        info("Giveaway entry: " + name + " (" + gwEntrants.size() + ")");
        return true;
    }

    static void testGiveaway() {
        if (gwActive) { info("Stop the running giveaway first"); return; }
        liveBots = gwMode == 18;
        gwEntrants.clear();
        for (String n : new String[]{"Notch", "jeb_", "Dream", "Technoblade", "Dinnerbone", "Grian", "Mumbo", "Skeppy", "Sapnap", "GeorgeNotFound", "Karl", "Quackity", "Tubbo", "Ranboo", "Fundy", "Punz", "Awesamdude", "Ph1LzA", "WilburSoot", "Philza"}) gwEntrants.add(n);
        for (int i = 21; i <= 30; i++) gwEntrants.add("Player" + i);
        finishGiveaway();
        gwEntrants.clear();
    }

    static void setupCoinflip(List<String> names, String win) {
        cfMatches.clear();
        List<String> cur = new ArrayList<>(names);
        int round = 1;
        while (cur.size() > 1) {
            List<String> next = new ArrayList<>();
            for (int i = 0; i + 1 < cur.size(); i += 2) {
                String a = cur.get(i), b = cur.get(i + 1);
                String w = a.equals(win) ? a : b.equals(win) ? b : (RNG.nextBoolean() ? a : b);
                cfMatches.add(new String[]{a, b, w, String.valueOf(round)});
                next.add(w);
            }
            if (cur.size() % 2 == 1) next.add(cur.get(cur.size() - 1));
            cur = next; round++;
        }
        int m = cfMatches.size();
        cfStart = new long[m]; cfDur = new long[m];
        long base = m <= 1 ? 3000 : Math.max(250, Math.min(2200, 12000 / m));
        long tt = 700;
        for (int i = 0; i < m; i++) {
            long d = (i == m - 1) ? 3200 : (m > 3 && i >= m - 3) ? 2200 : base;
            cfStart[i] = tt; cfDur[i] = d; tt += d;
        }
        slotRoll = m == 0 ? 1500 : tt + 300;
    }

    static void setupRoyale(List<String> names, String win) {
        brVictims.clear(); brKillers.clear(); brIndex.clear();
        List<String> vict = new ArrayList<>(names);
        vict.remove(win);
        Collections.shuffle(vict, RNG);
        int n = vict.size();
        brTime = new long[n];
        long gap = n <= 1 ? 1400 : Math.max(220, Math.min(1400, 9000 / n));
        List<String> alive = new ArrayList<>(names);
        for (int i = 0; i < n; i++) {
            String v = vict.get(i);
            alive.remove(v);
            brVictims.add(v);
            brKillers.add(alive.get(RNG.nextInt(alive.size())));
            brIndex.put(v, i);
            brTime[i] = 1800 + i * gap;
        }
        slotRoll = 1800 + n * gap + 900;
    }

    static final List<String> raceNames = new ArrayList<>();
    static double[] raceT = new double[0], racePh = new double[0], raceE = new double[0];
    static final long RACE_MS = 7000;

    static void setupRace(List<String> names, String win) {
        raceNames.clear();
        List<String> others = new ArrayList<>(names);
        others.remove(win);
        Collections.shuffle(others, RNG);
        raceNames.add(win);
        for (int i = 0; i < others.size() && raceNames.size() < 12; i++) raceNames.add(others.get(i));
        Collections.shuffle(raceNames, RNG);
        int n = raceNames.size();
        raceT = new double[n]; racePh = new double[n]; raceE = new double[n];
        for (int i = 0; i < n; i++) {
            boolean w = raceNames.get(i).equals(win);
            raceT[i] = RACE_MS * (w ? 1.0 : 1.05 + 0.3 * RNG.nextDouble());
            racePh[i] = RNG.nextDouble() * 6.28;
            raceE[i] = 0.72 + RNG.nextDouble() * 0.6;
        }
        slotRoll = 1500 + RACE_MS + 900;
    }

    static void twStart(String channel) {
        twStop();
        twChannel = channel.toLowerCase().replace("#", "").trim();
        if (twChannel.isEmpty()) return;
        twRun = true; twOn = true; twStatus = "Connecting...";
        Thread th = new Thread(DawnPay::twLoop, "dawnpay-twitch");
        th.setDaemon(true);
        th.start();
    }

    static void twStop() {
        twRun = false; twOn = false; twStatus = "Off";
        try { if (twSock != null) twSock.close(); } catch (Exception ignored) {}
    }

    static void twLoop() {
        final String chan = twChannel;
        while (twRun && chan.equals(twChannel)) {
            try (java.net.Socket sock = javax.net.ssl.SSLSocketFactory.getDefault().createSocket("irc.chat.twitch.tv", 6697)) {
                twSock = sock;
                sock.setSoTimeout(360_000);
                java.io.OutputStream out = sock.getOutputStream();
                java.io.BufferedReader in = new java.io.BufferedReader(new java.io.InputStreamReader(sock.getInputStream(), java.nio.charset.StandardCharsets.UTF_8));
                out.write(("PASS SCHMOOPIIE\r\nNICK justinfan" + (10000 + RNG.nextInt(80000)) + "\r\nJOIN #" + chan + "\r\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
                out.flush();
                twStatus = "Connecting #" + chan;
                String line;
                while (twRun && (line = in.readLine()) != null) {
                    if (line.startsWith("PING")) { out.write("PONG :tmi.twitch.tv\r\n".getBytes(java.nio.charset.StandardCharsets.UTF_8)); out.flush(); continue; }
                    if (line.contains(" 366 ") || line.contains(" 001 ")) twStatus = "Connected #" + chan;
                    int pi = line.indexOf(" PRIVMSG #");
                    if (pi > 0 && line.startsWith(":")) {
                        int ex = line.indexOf('!');
                        int ci = line.indexOf(" :", pi);
                        if (ex < 1 || ci < 0) continue;
                        String nick = line.substring(1, ex);
                        String text = line.substring(ci + 2).trim();
                        if (text.regionMatches(true, 0, "!boost", 0, 6)) twBoostQ.add(nick);
                        if (text.regionMatches(true, 0, "!join", 0, 5) && (text.length() == 5 || Character.isWhitespace(text.charAt(5)))) {
                            String arg = text.length() > 5 ? text.substring(5).trim() : "";
                            int sp = arg.indexOf(' ');
                            if (sp > 0) arg = arg.substring(0, sp);
                            twQueue.add(new String[]{nick, arg});
                        }
                    }
                }
            } catch (Exception e) {
                if (!twRun) break;
                twStatus = "Reconnecting...";
            }
            try { Thread.sleep(5000); } catch (InterruptedException ie) { break; }
        }
        if (!twRun) twStatus = "Off";
    }

    static final java.util.concurrent.ConcurrentLinkedQueue<String> twBoostQ = new java.util.concurrent.ConcurrentLinkedQueue<>();
    static final Map<String, String> twNameOf = new java.util.concurrent.ConcurrentHashMap<>();

    static void twDrain() {
        String bo;
        while ((bo = twBoostQ.poll()) != null) {
            String nm = twNameOf.get(bo.toLowerCase());
            liveBoost(nm != null ? nm : bo);
        }
        String[] j;
        while ((j = twQueue.poll()) != null) {
            if (!gwActive) continue;
            String key = j[0].toLowerCase();
            if (twJoined.contains(key)) continue;
            String nm = j[1].matches("\\w{3,16}") ? j[1] : j[0];
            if (gwEnter(nm)) { twJoined.add(key); twNameOf.put(key, nm); }
        }
    }

    static void finishGiveaway() {
        gwActive = false;
        if (gwEntrants.isEmpty()) {
            info("Giveaway over: nobody entered");
            gwLast = "Nobody entered";
            if (gwAuto) startGiveaway(gwPrize);
            return;
        }
        List<String> names = new ArrayList<>(gwEntrants);
        if (gwMode == 18) { startLive(names); return; }
        String win = names.get(RNG.nextInt(names.size()));
        Collections.shuffle(names, RNG);
        slotNames = names; slotWinIdx = names.indexOf(win); slotWinner = win; slotPrize = gwPrize;
        slotMode = gwMode;
        slotRoll = 5800;
        if (slotMode == 1 || slotMode == 7) setupCoinflip(names, win);
        else if (isElimMode(slotMode)) setupRoyale(names, win);
        else if (slotMode == 8) setupWheel(names, win);
        else if (slotMode == 17) setupChess(names, win);
        else if (isRaceMode(slotMode)) setupRace(names, win);
        for (String nn : names) skinRequest(nn);
        slotTotal = slotRoll + 4500;
        slotStart = System.currentTimeMillis(); slotLastIdx = -1; slotLanded = false; slotActive = true;
        pendingWin = win;
    }

    static int stepInt(int[] a, int v, int dir) {
        int idx = 0;
        for (int i = 0; i < a.length; i++) if (a[i] <= v) idx = i;
        idx = Math.max(0, Math.min(a.length - 1, idx + dir));
        return a[idx];
    }

    static void onBalanceUp(long d) {
        if (d < 0) {                                                    // spending stays a loss
            long loss = -d;
            long um = Math.min(loss, pendOut); pendOut -= um;
            long rest = loss - um;
            profitToday -= rest; profitSess -= rest;
            if (rest > 0) { unexplOut += rest; unexplOutTime = System.currentTimeMillis(); }
            return;
        }
        long u1 = Math.min(d, Math.max(0, payToday - payAcc)); payAcc += u1;
        long u2 = Math.min(d, Math.max(0, paySess - paySessAcc)); paySessAcc += u2;
        profitToday += d - u1; profitSess += d - u2;
        long rem = d - Math.max(u1, u2);
        if (rem > 0) { unexpl += rem; unexplTime = System.currentTimeMillis(); }
    }

    static long todayProfit() {
        return profitToday;
    }

    static long sessionProfit() {
        return profitSess;
    }

    static int tierFor(long amount) {
        int t = 0;
        for (int i = 1; i < tierMin.length; i++) if (amount >= tierMin[i]) t = i;
        return t;
    }

    static void normTiers(int pivot) {
        tierMin[0] = Math.max(1L, tierMin[0]);
        for (int k = Math.max(1, pivot + 1); k < tierMin.length; k++) if (tierMin[k] < tierMin[k - 1]) tierMin[k] = tierMin[k - 1];
        for (int k = pivot - 1; k >= 0; k--) if (tierMin[k] > tierMin[k + 1]) tierMin[k] = tierMin[k + 1];
    }

    static void stepTier(int i, int dir) {
        int idx = 0;
        for (int k = 0; k < PRESETS.length; k++) if (PRESETS[k] <= tierMin[i]) idx = k;
        if (PRESETS[idx] != tierMin[i] && dir > 0) idx--;       // custom value: next preset above
        idx = Math.max(0, Math.min(PRESETS.length - 1, idx + dir));
        tierMin[i] = PRESETS[idx];
        normTiers(i);
        save();
    }

    static void testAnimation(String name, long amount) {
        info("+" + fmt(amount) + " from " + name + " (test)");
        queueAnim(name, amount);
    }

    static void preview(int tier) {
        animQueue.clear();
        animName = null;
        startAnim("Santa", TIER_PREVIEW[tier], tier);
    }

    static void queueAnim(String name, long amount) { queueAnim(name, amount, tierFor(amount)); }

    static void queueAnim(String name, long amount, int tier) {
        if (animName == null) startAnim(name, amount, tier);
        else if (animQueue.size() < 8) animQueue.add(new Pay(name, amount, tier));
    }

    static void startAnim(String name, long amount, int tier) {
        animName = name; animAmount = amount; animTier = tier; animMs = TIER_MS[tier];
        animStart = System.currentTimeMillis(); animSoundNext = 0;
        play(SimpleSoundInstance.forUI(SoundEvents.PLAYER_LEVELUP, 1f));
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
        play(SimpleSoundInstance.forUI(SoundEvents.PLAYER_LEVELUP, 1f));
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
        long prev = current;
        current = found;
        if (prev < 0) { payAcc = payToday; paySessAcc = paySess; }      // everything paid so far is already inside this first reading
        else if (found != prev) onBalanceUp(found - prev);
        if (sessionBase < 0) { sessionBase = current; sessionStart = System.currentTimeMillis(); }
        String today = LocalDate.now().toString();
        if (baseline < 0 || !today.equals(baselineDate)) { baseline = current; baselineDate = today; payToday = 0; payAcc = 0; profitToday = 0; resetStats(); save(); }
    }

    // ===== Christmas menu =====
    static class Btn {
        final int x, y, w, h; final Supplier<String> label; final Runnable action; boolean active; long press;
        Btn(int x, int y, int w, int h, Supplier<String> label, Runnable action) {
            this.x = x; this.y = y; this.w = w; this.h = h; this.label = label; this.action = action;
        }
        boolean hit(double mx, double my) { return mx >= x && mx < x + w && my >= y && my < y + h; }
    }

    static class MenuScreen extends Screen {
        static final int PW = 420, PH = 240;
        static final String[] TABS = {"Auctions", "Giveaway", "Games", "Profit", "Stats", "Streak", "HUD", "Anims", "Settings"};
        static final int[] GW_MIN_STEPS = {1, 2, 3, 5, 10, 15, 30, 60};
        int tab, px, py, X, Y, CW;
        final List<Btn> btns = new ArrayList<>();

        MenuScreen(int tab) { super(Component.literal("DawnPay")); this.tab = Math.max(0, Math.min(TABS.length - 1, tab)); }

        @Override protected void init() {
            px = (this.width - PW) / 2; py = (this.height - PH) / 2;
            build();
        }

        void stepper(int y, Supplier<String> label, Runnable minus, Runnable plus) {
            btns.add(new Btn(X, y, 18, 16, () -> "-", minus));
            btns.add(new Btn(X + 22, y, CW - 44, 16, label, () -> {}));
            btns.add(new Btn(X + CW - 18, y, 18, 16, () -> "+", plus));
        }

        void build() {
            btns.clear();
            for (int i = 0; i < TABS.length; i++) {
                final int idx = i;
                Btn b = new Btn(px + 8, py + 28 + i * 19, 86, 17, () -> TABS[idx], () -> { tab = idx; build(); });
                b.active = i == tab;
                btns.add(b);
            }
            btns.add(new Btn(px + 8, py + PH - 46, 86, 16, () -> "Design: " + MENU_THEMES[menuTheme], () -> { menuTheme = (menuTheme + 1) % MENU_THEMES.length; save(); }));
            btns.add(new Btn(px + 8, py + PH - 26, 86, 16, () -> "Close", this::onClose));
            X = px + 108; Y = py + 36; CW = PW - 108 - 12;
            int y = Y;
            if (tab == 0) {
                int bw = (CW - 8) / 3;
                btns.add(new Btn(X, y, bw, 18, () -> "Start 5 min", () -> startAuction(5)));
                btns.add(new Btn(X + bw + 4, y, bw, 18, () -> "Start 10 min", () -> startAuction(10)));
                btns.add(new Btn(X + 2 * (bw + 4), y, bw, 18, () -> "Start 30 min", () -> startAuction(30)));
                btns.add(new Btn(X, y + 22, CW, 18, () -> "End auction", () -> { if (aucActive) finishAuction(); else aucDone = false; }));
            } else if (tab == 1) {
                int hw = (CW - 4) / 2;
                btns.add(new Btn(X, y, hw, 18, () -> gwActive ? "Restart (held item)" : "Start (held item)", MenuScreen::gwStartHeld));
                btns.add(new Btn(X + hw + 4, y, hw, 18, () -> gwActive ? "Draw winner now" : "Cancel", () -> { if (gwActive) finishGiveaway(); }));
                stepper(y + 22, () -> "Draw after " + gwMinutes + " min", () -> { gwMinutes = stepInt(GW_MIN_STEPS, gwMinutes, -1); save(); }, () -> { gwMinutes = stepInt(GW_MIN_STEPS, gwMinutes, 1); save(); });
                btns.add(new Btn(X, y + 42, hw, 16, () -> "Auto-repeat: " + (gwAuto ? "ON" : "OFF"), () -> { gwAuto = !gwAuto; save(); }));
                btns.add(new Btn(X + hw + 4, y + 42, hw, 16, () -> "Anim: " + GW_MODES[gwMode], () -> { gwMode = (gwMode + 1) % GW_MODES.length; save(); }));
                btns.add(new Btn(X, y + 62, hw, 16, () -> "Test animation", () -> { Minecraft.getInstance().gui.setScreen(null); testGiveaway(); }));
                btns.add(new Btn(X + hw + 4, y + 62, hw, 16, () -> "Twitch: " + (twRun ? "ON" : "OFF"), () -> {
                    if (twRun) { twStop(); save(); }
                    else if (!twChannel.isEmpty()) { twStart(twChannel); save(); }
                    else info("Use /giveaway twitch <channel> first");
                }));
            } else if (tab == 2) {
                int gcols = 3, gbw = (CW - 8) / 3;
                for (int i = 0; i < GW_MODES.length; i++) {
                    final int mi = i;
                    Btn gb = new Btn(X + (i % gcols) * (gbw + 4), y + (i / gcols) * 18, gbw, 15, () -> GW_MODES[mi], () -> { gwMode = mi; save(); build(); });
                    gb.active = gwMode == i;
                    btns.add(gb);
                }
                int hw2 = (CW - 4) / 2;
                btns.add(new Btn(X, y + 152, hw2, 18, () -> "Test this game", () -> { Minecraft.getInstance().gui.setScreen(null); testGiveaway(); }));
                btns.add(new Btn(X + hw2 + 4, y + 152, hw2, 18, () -> gwActive ? "Restart (held item)" : "Start (held item)", MenuScreen::gwStartHeld));
            } else if (tab == 3) {
                btns.add(new Btn(X, y, CW, 18, () -> "Reset profit to 0", MenuScreen::resetP));
            } else if (tab == 4) {
                stepper(y, () -> "Daily goal: " + (goalAmt <= 0 ? "off" : fmt(goalAmt)), () -> { goalAmt = stepLong(GOAL_STEPS, goalAmt, -1); save(); }, () -> { goalAmt = stepLong(GOAL_STEPS, goalAmt, 1); save(); });
            } else if (tab == 5) {
                int hw = (CW - 4) / 2;
                btns.add(new Btn(X, y, hw, 18, () -> "+1 Win", () -> { winstreak++; bestStreak = Math.max(bestStreak, winstreak); save(); }));
                btns.add(new Btn(X + hw + 4, y, hw, 18, () -> "Destroy streak", () -> { winstreak = 0; save(); }));
            } else if (tab == 6) {
                btns.add(new Btn(X, y, CW, 18, () -> "Move windows (drag them)", () -> Minecraft.getInstance().gui.setScreen(new HudEditScreen())));
                for (int i = 0; i < 3; i++) {
                    final int id = i;
                    btns.add(new Btn(X, y + 22 * (i + 1), CW, 18, () -> W_NAMES[id] + " window: " + stateName(id), () -> cycleWidget(id)));
                }
            } else if (tab == 7) {
                for (int i = 0; i < tierMin.length; i++) {
                    final int ti = i;
                    int ry = y + i * 19;
                    btns.add(new Btn(X, ry, 18, 16, () -> "-", () -> stepTier(ti, -1)));
                    btns.add(new Btn(X + 22, ry, CW - 98, 16, () -> (ti + 1) + ". " + TIER_NAMES[ti] + "  " + fmt(tierMin[ti]), () -> {}));
                    btns.add(new Btn(X + CW - 72, ry, 18, 16, () -> "+", () -> stepTier(ti, 1)));
                    btns.add(new Btn(X + CW - 50, ry, 50, 16, () -> "Preview", () -> { Minecraft.getInstance().gui.setScreen(null); preview(ti); }));
                }
            } else {
                btns.add(new Btn(X, y, CW, 18, () -> "Menu design: " + MENU_THEMES[menuTheme], () -> { menuTheme = (menuTheme + 1) % MENU_THEMES.length; save(); }));
                btns.add(new Btn(X, y + 22, CW, 18, () -> "Menu opacity: " + (MENU_ALPHA[menuAlpha] * 100 / 255) + "%", () -> { menuAlpha = (menuAlpha + 1) % MENU_ALPHA.length; save(); }));
                btns.add(new Btn(X, y + 44, CW, 18, () -> "Payment animations: " + (animOn ? "ON" : "OFF"), () -> { animOn = !animOn; save(); }));
                btns.add(new Btn(X, y + 66, CW, 18, () -> "Sounds: " + (soundOn ? "ON" : "OFF"), () -> { soundOn = !soundOn; save(); }));
                btns.add(new Btn(X, y + 88, CW, 18, () -> "HUD see-through: " + (100 - HUD_ALPHA[hudAlpha] * 100 / 255) + "%", () -> { hudAlpha = (hudAlpha + 1) % HUD_ALPHA.length; save(); }));
                stepper(y + 132, () -> "Pay limit: " + (payMax <= 0 ? "off" : fmt(payMax)), () -> { payMax = stepLong(PAYMAX_STEPS, payMax, -1); save(); }, () -> { payMax = stepLong(PAYMAX_STEPS, payMax, 1); save(); });
                btns.add(new Btn(X, y + 110, CW, 18, () -> "Payer figure skin: " + (realSkin ? "real skin" : "duck"), () -> { realSkin = !realSkin; save(); }));
            }
        }

        static void gwStartHeld() { startGiveawayHeld(); }
        static void resetP() { resetProfit(); }

        void card(GuiGraphicsExtractor g, int x, int y, int w, int h, int mt) {
            rrect(g, x - 1, y - 1, w + 2, h + 2, 8, mt == 3 ? 0x22FFFFFF : ((MACCENT[mt] & 0xFFFFFF) | 0x40000000));
            rrect(g, x, y, w, h, 7, argb(0.36f, 0x000000));
        }

        @Override public void extractRenderState(GuiGraphicsExtractor g, int mx, int my, float delta) {
            super.extractRenderState(g, mx, my, delta);
            long now = System.currentTimeMillis();
            int mt = menuTheme;
            int[] pal = MPAL[mt];
            int accent = MACCENT[mt];
            int pa = MENU_ALPHA[menuAlpha];
            rrect(g, px - 2, py - 2, PW + 4, PH + 4, 10, argb(0.30f, 0x000000));
            rrect(g, px - 1, py - 1, PW + 2, PH + 2, 9, (mt == 3 ? 0x40FFFFFF : ((accent & 0xFFFFFF) | 0xAA000000)));
            rrect(g, px, py, PW, PH, 8, (pa << 24) | MPANEL[mt]);
            int nd = mt == 3 ? 0 : 22;
            for (int i = 0; i < nd; i++) {
                float fx = px + 6 + ((i * 61) % (PW - 12)) + (float) Math.sin(now / 700.0 + i) * 5f;
                float fy = mt == 0 ? py + ((now / 30f + i * 37) % PH) : py + PH - ((now / 40f + i * 41) % PH);
                if (fx < px + 4 || fx > px + PW - 4) continue;
                int dc = mt == 0 ? 0xFFFFFF : mt == 1 ? 0xFF9A2E : 0xBFEFFF;
                dot(g, fx, fy, mt == 2 ? 2.4f : 1.6f, argb(mt == 2 ? 0.25f : 0.5f, dc));
            }
            rrect(g, px + 4, py + 26, 94, PH - 30, 6, argb(0.28f, 0x000000));
            line(g, MENU_TITLES[mt], px + 10, py + 9, pal[0]);
            g.fill(px + 10, py + 21, px + PW - 10, py + 22, (accent & 0xFFFFFF) | 0x66000000);
            card(g, px + 100, py + 28, PW - 108, PH - 36, mt);
            for (Btn b : btns) drawBtn(g, font, b, b.hit(mx, my), mt);

            int tx = X, ty = Y + 24;
            if (tab == 0) {
                ty = Y + 50;
                if (aucActive) {
                    line(g, "Item: " + aucItem, tx, ty, pal[1]); ty += 11;
                    line(g, "Time left: " + mmss(aucEnd - now), tx, ty, pal[0]); ty += 11;
                    var top = sortedBids();
                    if (top.isEmpty()) line(g, "No bids yet - bids are payments you receive.", tx, ty, pal[4]);
                    for (int i = 0; i < Math.min(5, top.size()); i++) {
                        line(g, (i + 1) + ". " + top.get(i).getKey() + "  " + fmt(top.get(i).getValue()), tx, ty, i == 0 ? pal[2] : pal[1]);
                        ty += 11;
                    }
                } else if (aucDone) {
                    line(g, "Last auction: " + aucItem, tx, ty, pal[1]); ty += 11;
                    line(g, aucWinner == null ? "No bids." : "Winner: " + aucWinner + " with " + fmt(aucWinAmount), tx, ty, pal[2]); ty += 11;
                    line(g, "Give the item to the winner yourself.", tx, ty, pal[4]);
                } else {
                    line(g, "Hold the item you want to sell and press Start.", tx, ty, pal[1]); ty += 11;
                    line(g, "The highest total payment you receive wins.", tx, ty, pal[4]);
                }
            } else if (tab == 1) {
                ty = Y + 86;
                String me = Minecraft.getInstance().player == null ? "<yourname>" : Minecraft.getInstance().player.getName().getString();
                if (gwActive) {
                    line(g, "RUNNING: " + trunc(gwPrize, 30), tx, ty, pal[2]); ty += 11;
                    line(g, "Time left " + mmss(gwEnd - now) + "   Entrants " + gwEntrants.size(), tx, ty, pal[0]); ty += 11;
                } else {
                    line(g, "Not running. Hold the prize and press Start.", tx, ty, pal[1]); ty += 11;
                    line(g, gwLast.isEmpty() ? "No giveaway yet." : "Last: " + trunc(gwLast, 40), tx, ty, pal[0]); ty += 11;
                }
                line(g, "Join: /msg " + me + " <anything>", tx, ty, pal[4]); ty += 11;
                line(g, "Twitch: " + twStatus + (twRun ? "  (!join <name>)" : "  (/giveaway twitch <channel>)"), tx, ty, pal[4]); ty += 11;
                StringBuilder sb = new StringBuilder();
                for (String e : gwEntrants) { if (sb.length() > 0) sb.append(", "); sb.append(e); }
                line(g, sb.length() == 0 ? "Entrants: -" : "Entrants: " + trunc(sb.toString(), 42), tx, ty, pal[1]);
            } else if (tab == 2) {
                ty = Y + 130;
                line(g, "Selected: " + GW_MODES[gwMode], tx, ty, pal[2]); ty += 11;
                line(g, GW_DESC[gwMode], tx, ty, pal[1]);
            } else if (tab == 3) {
                ty = Y + 28;
                long diff = todayProfit();
                line(g, "Today: " + signed(diff), tx, ty, diff >= 0 ? pal[2] : pal[3]); ty += 11;
                line(g, "Balance: " + (current >= 0 ? fmt(current) : "unknown"), tx, ty, pal[1]); ty += 11;
                long sd = sessionProfit();
                double hours = Math.max(0.01, (now - sessionStart) / 3_600_000.0);
                long perHour = Math.round(sd / hours);
                line(g, "Session: " + signed(sd) + "   (" + signed(perHour) + "/h)", tx, ty, sd >= 0 ? pal[2] : pal[3]); ty += 14;
                line(g, "Recent payments:", tx, ty, pal[0]); ty += 11;
                int n = 0;
                for (String hh : history) { if (n++ >= 5) break; line(g, hh, tx, ty, pal[4]); ty += 10; }
                if (history.isEmpty()) line(g, "None yet.", tx, ty, pal[4]);
                ty += 4;
                line(g, "/profit reset | add <x> | sub <x>", tx, py + PH - 20, pal[4]);
            } else if (tab == 4) {
                ty = Y + 24;
                if (goalAmt > 0) {
                    float pr = clamp01(profitToday / (float) goalAmt);
                    rrect(g, tx, ty, CW, 10, 5, argb(0.35f, 0x000000));
                    if (pr > 0.01f) rrect(g, tx, ty, Math.max(10, (int) (CW * pr)), 10, 5, pal[2]);
                    String ps = (int) (pr * 100) + "%";
                    g.text(font, ps, tx + CW / 2 - font.width(ps) / 2, ty + 1, 0xFFFFFFFF, true);
                    ty += 16;
                }
                line(g, "Received today: " + fmt(payToday) + "   (" + statCount + " payments)", tx, ty, pal[1]); ty += 11;
                line(g, statBiggest > 0 ? "Biggest: " + fmt(statBiggest) + " from " + trunc(statBiggestFrom, 16) : "Biggest: -", tx, ty, pal[0]); ty += 14;
                line(g, "Top payers today:", tx, ty, pal[0]); ty += 11;
                List<Map.Entry<String, Long>> top = new ArrayList<>(payerToday.entrySet());
                top.sort((x1, x2) -> Long.compare(x2.getValue(), x1.getValue()));
                for (int i = 0; i < Math.min(5, top.size()); i++) {
                    line(g, (i + 1) + ". " + trunc(top.get(i).getKey(), 16) + "  " + fmt(top.get(i).getValue()), tx, ty, i == 0 ? pal[2] : pal[1]);
                    ty += 10;
                }
                if (top.isEmpty()) line(g, "No payments yet.", tx, ty, pal[4]);
            } else if (tab == 5) {
                ty = Y + 28;
                line(g, "Current streak: " + winstreak, tx, ty, pal[0]); ty += 11;
                line(g, "Best streak: " + bestStreak, tx, ty, pal[1]); ty += 16;
                line(g, "/winstreak  - add a win", tx, ty, pal[4]); ty += 11;
                line(g, "/winstreak destroy  - reset the streak", tx, ty, pal[4]);
            } else if (tab == 6) {
                ty = Y + 92;
                line(g, "Each window has its own design.", tx, ty, pal[1]); ty += 11;
                line(g, "Click a window button to switch; after the last it hides.", tx, ty, pal[4]); ty += 11;
                line(g, "Editor: first button or /dawnpay hud", tx, ty, pal[4]);
            } else if (tab == 7) {
                ty = Y + 7 * 19 + 2;
                line(g, "Exact value: /dawnpay tier <1-7> <amount>", tx, ty, pal[4]);
            } else {
                ty = Y + 94;
                line(g, "Payment animation from " + fmt(tierMin[0]) + " (Anims tab)", tx, ty, pal[1]); ty += 16;
                line(g, "Keys: M = menu, K = /ah (change in Controls)", tx, ty, pal[4]); ty += 11;
                line(g, "/dawnpay hud | test | min | tier | debug", tx, ty, pal[4]); ty += 11;
                line(g, "/profit, /giveaway, /auctions, /winstreak", tx, ty, pal[4]);
            }
        }

        void line(GuiGraphicsExtractor g, String s, int x, int y, int color) { g.text(font, s, x, y, color, true); }

        @Override public boolean mouseClicked(MouseButtonEvent event, boolean doubled) {
            for (Btn b : new ArrayList<>(btns)) if (b.hit(event.x(), event.y())) { b.press = System.currentTimeMillis(); clickSound(); b.action.run(); return true; }
            return super.mouseClicked(event, doubled);
        }
    }

    // ===== HUD windows: draggable, each with its own seasonal design =====
    static final int W_STREAK = 0, W_PROFIT = 1, W_AUCTION = 2;
    static final String[] W_NAMES = {"Win Streak", "Profit", "Auction"};
    static final String[] THEMES = {"Christmas", "Halloween", "Summer"};
    static final String[] MENU_TITLES = {"* Merry Christmas! *", "* Happy Halloween! *", "* Summer Vibes! *", "DawnPay"};
    static final String[] MENU_THEMES = {"Christmas", "Halloween", "Summer", "Dark"};
    static final int[][] MPAL = {
        {0xFFFFD34D, 0xFFFFFFFF, 0xFF7CFF8A, 0xFFFF7A7A, 0xFFB8D8C0, 0xFFFFFFFF},
        {0xFFFF9A2E, 0xFFEADCF5, 0xFFA6F27A, 0xFFFF6B6B, 0xFFA08BBF, 0xFFFF8A1F},
        {0xFFFFE08A, 0xFFFFFFFF, 0xFF9BFFB0, 0xFFFF9A9A, 0xFFD6EEF8, 0xFFFFFFFF},
        {0xFF8FD0FF, 0xFFFFFFFF, 0xFF7CFF8A, 0xFFFF7A7A, 0xFFA0A4B0, 0xFFFFFFFF}};
    static final int[] MPANEL = {0x0F3A24, 0x1B1030, 0x1E7FA8, 0x0B0C10};
    static final int[] MACCENT = {0xFFC62832, 0xFFFF7A00, 0xFFFFC93C, 0xFF4C7BD8};
    static final int[] MENU_ALPHA = {0x50, 0x70, 0x90, 0xB0, 0xD0, 0xF0};
    static int menuAlpha = 1;
    static final int[][] FRAME = {{0xFFC62832, 0xFFFFFFFF}, {0xFFFF7A00, 0xFF1A0F24}, {0xFFFFC93C, 0xFF1AA5C8}};
    // button colours per design: base, hover, active, outline, lower edge, active lower edge, top cap
    static final int[][] BTN = {
        {0xFFB3202A, 0xFFD93A44, 0xFF2E8B4E, 0xFF0E2A1A, 0xFF7A1019, 0xFF1F6137, 0xCCFFFFFF},
        {0xFF5B2A86, 0xFF7A3CB0, 0xFFE2701A, 0xFF120A1C, 0xFF3A1A57, 0xFF9A4A0E, 0x88FF9A2E},
        {0xFF1A8FB8, 0xFF2DB0DC, 0xFFF5A623, 0xFF083050, 0xFF106A8A, 0xFFB87510, 0xAAFFFFFF},
        {0xFF1B1E26, 0xFF2A2F3B, 0xFF2F4F9A, 0xFF0A0B10, 0xFF1B1E26, 0xFF2E55A0, 0x55FFFFFF}};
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
            long diff = todayProfit();
            l.add(new Line("Today: " + signed(diff), diff >= 0 ? 1 : 2));
            {
                long sd = sessionProfit();
                l.add(new Line("Session: " + signed(sd), sd >= 0 ? 1 : 2));
                if (now - sessionStart >= 60_000) {
                    double hours = (now - sessionStart) / 3_600_000.0;
                    l.add(new Line(signed(Math.round(sd / hours)) + " / hour", 3));
                } else l.add(new Line("-- / hour", 3));
            }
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

    static final int[] HUD_ALPHA = {0x20, 0x38, 0x50, 0x70, 0xA0};
    static int hudAlpha = 2;
    static float hudA() { return HUD_ALPHA[hudAlpha] / 255f; }

    static void bgChristmas(GuiGraphicsExtractor g, int x, int y, int w, int h, long now) {
        float a = hudA();
        rrect(g, x - 1, y - 1, w + 2, h + 2, 8, argb(Math.min(1f, a * 1.6f), 0xC62832));
        rrect(g, x, y, w, h, 7, argb(a, 0x0F3A22));
        for (int i = x + 6, q = 0; i < x + w - 4; i += 9, q++) dot(g, i, y + 2, 2.4f + (q % 3) * 0.5f, argb(0.8f, 0xFFFFFF));
        for (int k = 0; k < 9; k++) {
            int sx = x + 3 + (k * 37) % Math.max(1, w - 6);
            int sy = y + 16 + (int) (((now / 45) + k * 23) % Math.max(1, h - 30));
            dot(g, sx, sy, 1f, argb(0.7f, 0xFFFFFF));
        }
        int gy = y + h - 5;
        rrect(g, x + 3, gy, w - 6, 3, 1, argb(0.7f, 0xEFF6FF));
        rrect(g, x + 7, gy - 8, 8, 8, 2, argb(0.85f, 0xC62832));
        g.fill(x + 10, gy - 8, x + 12, gy, argb(0.9f, 0xFFD34D));
        int tx = x + w - 11;
        boolean blink = ((now / 500) & 1) == 0;
        dot(g, tx, gy - 3, 4f, argb(0.85f, 0x2E9B4E));
        dot(g, tx, gy - 8, 3f, argb(0.85f, 0x2E9B4E));
        dot(g, tx, gy - 12, 2f, argb(0.85f, 0x2E9B4E));
        dot(g, tx, gy - 15, 1.3f, argb(0.95f, blink ? 0xFF4040 : 0xFFE04D));
    }

    static void bgHalloween(GuiGraphicsExtractor g, int x, int y, int w, int h, long now) {
        float a = hudA();
        int edge = ((now / 600) & 1) == 0 ? 0xFF7A1A : 0xE0620F;
        rrect(g, x - 1, y - 1, w + 2, h + 2, 8, argb(Math.min(1f, a * 1.7f), edge));
        rrect(g, x, y, w, h, 7, argb(a, 0x1A0E30));
        for (int k = 0; k < 6; k++) if (((now / 500) + k) % 3 != 0) {
            int sx = x + 14 + (k * 41) % Math.max(1, w - 28), sy = y + 17 + (k * 13) % Math.max(1, h - 34);
            dot(g, sx, sy, 0.9f, argb(0.7f, 0xFFE9A8));
        }
        dot(g, x + w - 11, y + 10, 5f, argb(0.85f, 0xFFE9A8));
        dot(g, x + 11, y + h - 9, 5f, argb(0.9f, 0xFF8A1F));
        g.fill(x + 10, y + h - 15, x + 12, y + h - 13, argb(0.9f, 0x3FA34D));
        g.fill(x + 8, y + h - 10, x + 10, y + h - 8, argb(0.9f, 0x1A0A00));
        g.fill(x + 12, y + h - 10, x + 14, y + h - 8, argb(0.9f, 0x1A0A00));
        float bx = x + 8 + (now / 45) % Math.max(1, w - 18);
        float by = y + h - 20 + (float) Math.sin(now / 280.0) * 3f;
        float fl = (float) Math.sin(now / 90.0) * 1.5f;
        ellipse(g, bx - 3, by - fl, 3f, 1.3f, argb(0.85f, 0xB49AD8));
        ellipse(g, bx + 3, by - fl, 3f, 1.3f, argb(0.85f, 0xB49AD8));
        dot(g, bx, by, 1.4f, argb(0.9f, 0xB49AD8));
    }

    static void bgSummer(GuiGraphicsExtractor g, int x, int y, int w, int h, long now) {
        float a = hudA();
        rrect(g, x - 1, y - 1, w + 2, h + 2, 8, argb(Math.min(1f, a * 1.6f), 0xF5C25A));
        rrect(g, x, y, w, h, 7, argb(a, 0x2E9BD8));
        dot(g, x + w - 11, y + 10, 5f, argb(0.9f, 0xFFD83A));
        boolean rays = ((now / 450) & 1) == 0;
        for (int i = 0; i < 8; i++) {
            double an = i * Math.PI / 4 + (rays ? 0.2 : 0);
            dot(g, (float) (x + w - 11 + Math.cos(an) * 8.5), (float) (y + 10 + Math.sin(an) * 8.5), 0.9f, argb(0.8f, 0xFFEE9A));
        }
        float cx = x + 6 + (now / 110) % Math.max(1, w - 30);
        ellipse(g, cx + 6, y + 6, 6f, 2f, argb(0.75f, 0xFFFFFF));
        ellipse(g, cx + 9, y + 4.5f, 3.5f, 1.8f, argb(0.75f, 0xFFFFFF));
        rrect(g, x + 2, y + h - 8, w - 4, 5, 2, argb(0.55f, 0x2E86C8));
        for (int i = x + 4; i < x + w - 4; i += 6) dot(g, i + (int) ((now / 150) % 6) % 6 * 0.5f, y + h - 7 + (float) Math.sin(now / 200.0 + i) * 0.8f, 1f, argb(0.8f, 0xFFFFFF));
        rrect(g, x + 2, y + h - 4, w - 4, 2, 1, argb(0.7f, 0xF3D69B));
    }

    static void drawPanel(GuiGraphicsExtractor g, Font font, int id, int x, int y, Content c, int w, int h, long now) {
        int th = wth[id];
        if (th == 0) bgChristmas(g, x, y, w, h, now);
        else if (th == 1) bgHalloween(g, x, y, w, h, now);
        else bgSummer(g, x, y, w, h, now);
        int[] pal = PAL[th];
        boolean sh = true;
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

    static void drawBtn(GuiGraphicsExtractor g, Font font, Btn b, boolean hover) { drawBtn(g, font, b, hover, menuTheme); }

    static void drawBtn(GuiGraphicsExtractor g, Font font, Btn b, boolean hover, int th) {
        long age = System.currentTimeMillis() - b.press;
        boolean pressed = age >= 0 && age < 140;
        int in = pressed ? 1 : 0;
        int x = b.x + in, y = b.y + in, w = b.w - 2 * in, h = b.h - 2 * in;
        int r = Math.max(3, Math.min(h / 2, 9));
        int accent = th == 3 ? 0x6EA0FF : (MACCENT[th] & 0xFFFFFF);
        rrect(g, x, y + 1, w, h, r, argb(0.25f, 0x000000));                      // soft shadow
        rrect(g, x, y, w, h, r, argb(b.active ? 0.78f : hover ? 0.62f : 0.5f, 0x000000));
        if (b.active) rrect(g, x, y, w, h, r, argb(0.14f, 0xFFFFFF));
        if (hover) rrect(g, x, y, w, h, r, argb(0.13f, 0xFFFFFF));
        if (pressed) rrect(g, x, y, w, h, r, argb(0.28f * (1f - age / 140f), 0xFFFFFF));
        g.fill(x + r, y + 1, x + w - r, y + 2, argb(0.20f, 0xFFFFFF));              // glossy top edge
        if (b.active) g.fill(x + r, y + h - 2, x + w - r, y + h - 1, argb(0.85f, 0xFFFFFF));   // white underline for the chosen one
        String s = b.label.get();
        g.text(font, s, x + (w - font.width(s)) / 2, y + (h - 8) / 2 + 1, b.active ? 0xFFFFFFFF : hover ? 0xFFFFFFFF : 0xFFE6E6E6, true);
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
            for (Btn b : new ArrayList<>(btns)) if (b.hit(mx, my)) { b.press = System.currentTimeMillis(); clickSound(); b.action.run(); return true; }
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
            long age = now - t.start;
            int tw = font.width(t.text);
            float sl = easeOutBack(clamp01(age / 320f));
            float fade = age > 4600 ? clamp01((5000 - age) / 400f) : 1f;
            if (fade < 0.06f) continue;
            int xo = (int) ((1f - sl) * (tw + 24));
            int acc = t.text.startsWith("+") ? 0x55FF7A : t.text.startsWith("-") ? 0xFF6B6B : 0xFFD34D;
            rrect(g, w - tw - 16 + xo, ty - 3, tw + 12, 15, 6, argb(Math.min(0.85f, hudA() * 1.25f) * fade, 0x000000));
            rrect(g, w - tw - 16 + xo, ty - 3, 3, 15, 1, argb(fade, acc));
            g.text(font, t.text, w - tw - 9 + xo, ty + 1, argb(fade, acc), true);
            ty += 18;
        }

        if (gwActive) drawGiveawayHud(g, font, w, h, now);

        if (animName != null) {
            long t = now - animStart;
            if (t > animMs) {
                animName = null;
                Pay nx = animQueue.poll();
                if (nx != null) startAnim(nx.name(), nx.amount(), nx.tier());
            } else drawAnimation(g, font, w, h, t);
        }
        if (slotActive) {
            long ts = now - slotStart;
            if (ts > slotTotal) { slotActive = false; if (gwAuto && !gwActive) startGiveaway(gwPrize); }
            else drawSlot(g, font, w, h, ts);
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
            return modelFromImage(img, true);
        } catch (Throwable e) {
            return fallbackModel();
        }
    }

    static List<Part> modelFromImage(BufferedImage img, boolean slim) {
        int aw = slim ? 3 : 4;
        boolean modern = img.getHeight() >= 64;
        List<Part> l = new ArrayList<>();
        l.add(skinPart(img, -4, 20, -2, 4, 12, 4, 0, 16, 0, 32, false));                                   // right leg
        l.add(modern ? skinPart(img, 0, 20, -2, 4, 12, 4, 16, 48, 0, 48, false) : skinPart(img, 0, 20, -2, 4, 12, 4, 0, 16, 0, 32, false));   // left leg
        l.add(skinPart(img, -4 - aw, 8, -2, aw, 12, 4, 40, 16, 40, 32, false));                            // right arm (hanging)
        l.add(skinPart(img, -4, 8, -2, 8, 12, 4, 16, 16, 16, 32, false));                                  // body
        int lbu = modern ? 32 : 40, lbv = modern ? 48 : 16, lou = modern ? 48 : 40, lov = modern ? 48 : 32;
        l.add(grp(skinRows(img, 4, 4, -2, aw, 12, 4, lbu, lbv, lou, lov, true, 6, 6), 1));                // raised arm: upper part
        l.add(grp(skinRows(img, 4, -2, -2, aw, 12, 4, lbu, lbv, lou, lov, true, 0, 6), 2));               // raised arm: forearm + hand
        l.add(skinPart(img, -4, 0, -4, 8, 8, 8, 0, 0, 32, 0, false));                                     // head + hat
        l.add(grp(solidPart(5, -7, -1, 2, 5, 2, 0x7A5C33), 2));                                            // sign post
        return l;
    }

    static final Map<String, List<Part>> modelCache = new HashMap<>();
    static boolean realSkin = true;

    static List<Part> modelFor(String name) {
        if (!realSkin || name == null) return MODEL;
        String key = name.toLowerCase(Locale.ROOT);
        BufferedImage img = skinImg.get(key);
        if (img == null) { skinRequest(name); return MODEL; }
        List<Part> l = modelCache.get(key);
        if (l == null) {
            try { l = modelFromImage(img, skinSlim.contains(key)); } catch (Throwable e) { l = MODEL; }
            modelCache.put(key, l);
        }
        return l;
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

    static int smoothTexel(int[][] face, int i, int j, int w, int h, float fu, float fv) {
        float u = i + fu - 0.5f, v = j + fv - 0.5f;
        int i0 = (int) Math.floor(u), j0 = (int) Math.floor(v);
        float tx = u - i0, ty = v - j0, sr = 0f, sg = 0f, sb = 0f, sw = 0f;
        for (int dj = 0; dj < 2; dj++) for (int di = 0; di < 2; di++) {
            int ii = Math.max(0, Math.min(w - 1, i0 + di)), jj = Math.max(0, Math.min(h - 1, j0 + dj));
            int c = face[jj][ii];
            if ((c >>> 24) < 128) continue;
            float wt = (di == 0 ? 1f - tx : tx) * (dj == 0 ? 1f - ty : ty);
            sr += ((c >> 16) & 255) * wt; sg += ((c >> 8) & 255) * wt; sb += (c & 255) * wt; sw += wt;
        }
        if (sw <= 0f) return face[j][i];
        return 0xFF000000 | ((int) (sr / sw) << 16) | ((int) (sg / sw) << 8) | (int) (sb / sw);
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
        final int sub = Math.max(1, Math.min(4, (int) Math.ceil(S)));        // each skin pixel is drawn smoothed in sub x sub cells
        ellipse(g, cx, feetY + 3, 15f * S, 2.6f * S, argb(0.28f, 0x000000));  // soft ground shadow
        float spx = (float) (cx + 5.5 * ca * S), spy = feetY + (10 - 32) * S;     // shoulder
        float epx = spx, epy = feetY + (4 - 32) * S;                                // elbow
        List<Part> order = new ArrayList<>(modelFor(animName));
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
                for (int sj = 0; sj < sub; sj++) for (int si = 0; si < sub; si++) {
                    int col = shade(smoothTexel(face, i, j, p.w, p.h, (si + 0.5f) / sub, (sj + 0.5f) / sub), 1.0f);
                    int x1 = (int) Math.round(cx + ((p.ox + i + (float) si / sub) * ca + z * sa) * S);
                    int x2 = (int) Math.round(cx + ((p.ox + i + (float) (si + 1) / sub) * ca + z * sa) * S);
                    int y1 = (int) Math.round(feetY + (p.oy + j + (float) sj / sub - 32) * S);
                    int y2 = (int) Math.round(feetY + (p.oy + j + (float) (sj + 1) / sub - 32) * S);
                    g.fill(Math.min(x1, x2), y1, Math.max(x1, x2), y2, col);
                }
            }
            if (Math.abs(sa) > 0.02) {
                boolean xMax = sa > 0;
                int[][] side = xMax ? p.left : p.right;
                double x = xMax ? p.ox + p.w : p.ox;
                for (int j = 0; j < p.h; j++) for (int k = 0; k < p.d; k++) {
                    int c = side[j][k];
                    if ((c >>> 24) < 128) continue;
                    for (int sj = 0; sj < sub; sj++) for (int si = 0; si < sub; si++) {
                        int col = shade(smoothTexel(side, k, j, p.d, p.h, (si + 0.5f) / sub, (sj + 0.5f) / sub), 0.78f);
                        int x1 = (int) Math.round(cx + (x * ca + (p.oz + k + (float) si / sub) * sa) * S);
                        int x2 = (int) Math.round(cx + (x * ca + (p.oz + k + (float) (si + 1) / sub) * sa) * S);
                        int y1 = (int) Math.round(feetY + (p.oy + j + (float) sj / sub - 32) * S);
                        int y2 = (int) Math.round(feetY + (p.oy + j + (float) (sj + 1) / sub - 32) * S);
                        g.fill(Math.min(x1, x2), y1, Math.max(x1, x2), y2, col);
                    }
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
        float nsc = Math.max(1f, Math.min(1.5f, 110f / Math.max(1, font.width(name))));
        int sw = Math.max(90, (int) (Math.max(font.width(name) * nsc, font.width(amt)) + 22));
        int sh = Math.max(44, sw * 11 / 20);
        int sx = (int) (cx + 6 * Math.cos(ang) * S) - sw / 2;
        int sy = (int) (feetY + (-7 - 32) * S) - sh;
        rrect(g, sx - 1, sy + 4, sw + 4, sh, 7, 0x55000000);                    // soft shadow
        rrect(g, sx - 3, sy - 3, sw + 6, sh + 6, 8, 0xFF5E4527);                // dark oak outline
        rrect(g, sx, sy, sw, sh, 6, 0xFFB8945F);                                // oak planks
        for (int ly = sy + sh / 4; ly < sy + sh - 3; ly += sh / 4) g.fill(sx + 4, ly, sx + sw - 4, ly + 1, 0x26000000);   // plank lines
        rrect(g, sx + 3, sy + 2, sw - 6, 3, 2, 0x55FFFFFF);                     // light top edge
        dot(g, sx + 6, sy + 6, 1.6f, 0xFF4A3820);                               // nails
        dot(g, sx + sw - 6, sy + 6, 1.6f, 0xFF4A3820);
        var m = g.pose();
        m.pushMatrix();
        m.translate(sx + sw / 2f, sy + sh / 2f - 12f);
        m.scale(nsc, nsc);
        g.text(font, name, -font.width(name) / 2, 0, 0xFF1A1208, false);
        m.popMatrix();
        g.text(font, amt, sx + (sw - font.width(amt)) / 2, sy + sh / 2 + 4, 0xFF3A2A12, false);
    }

    // ----- animation helpers (stateless: everything is computed from the time t) -----
    static float rnd(int a, int b) {
        int h = a * 374761393 + b * 668265263;
        h = (h ^ (h >>> 13)) * 1274126177;
        h ^= h >>> 16;
        return (h & 0xFFFFFF) / (float) 0x1000000;
    }

    static int argb(float a, int rgb) {
        int ai = (int) (Math.max(0f, Math.min(1f, a)) * 255f);
        return (ai << 24) | (rgb & 0xFFFFFF);
    }

    static int hue(float h) { return java.awt.Color.HSBtoRGB(h - (float) Math.floor(h), 0.85f, 1f) & 0xFFFFFF; }

    static void disc(GuiGraphicsExtractor g, float cx, float cy, float r, int col) { dot(g, cx, cy, r, col); }

    static void ring(GuiGraphicsExtractor g, float cx, float cy, float r, int rgb, float alpha) {
        int n = 72;
        for (int i = 0; i < n; i++) {
            double a = i * 2 * Math.PI / n;
            int x = (int) (cx + Math.cos(a) * r), y = (int) (cy + Math.sin(a) * r * 0.8);
            dot(g, x, y, 1.8f, argb(alpha, rgb));
        }
    }

    // mode 0 = colourful, 1 = fire, 2 = gold
    static void burst(GuiGraphicsExtractor g, float cx, float cy, long age, int seed, float radius, int count, int mode) {
        final float life = 1400f;
        if (age < 0 || age > life) return;
        float p = age / life, e = 1f - (1f - p) * (1f - p), fade = 1f - p;
        float bh = rnd(seed, 1);
        if (mode == 1 && age < 700) {
            float fr = radius * 0.55f * (1f - (1f - age / 700f) * (1f - age / 700f));
            float fa = 1f - age / 700f;
            disc(g, cx, cy, fr, argb(0.35f * fa, 0xFF6A00));
            disc(g, cx, cy, fr * 0.6f, argb(0.5f * fa, 0xFFD23C));
            disc(g, cx, cy, fr * 0.25f, argb(0.8f * fa, 0xFFFFFF));
        } else if (age < 160) {
            disc(g, cx, cy, radius * 0.25f * (age / 160f), argb(0.9f * (1f - age / 160f), 0xFFFFFF));
        }
        for (int i = 0; i < count; i++) {
            float a = (float) (i * 2 * Math.PI / count) + rnd(seed, i + 10) * 0.5f;
            float sp = 0.5f + 0.5f * rnd(seed, i + 50);
            float d = radius * sp * e;
            int rgb = mode == 1 ? hue(0.02f + 0.12f * rnd(seed, i + 90)) : mode == 2 ? ((i & 1) == 0 ? 0xFFD700 : 0xFFF2A0) : hue(bh + 0.3f * rnd(seed, i + 90));
            for (int k = 0; k < 3; k++) {
                float dd = d * (1f - k * 0.07f);
                float x = cx + (float) Math.cos(a) * dd, y = cy + (float) Math.sin(a) * dd + 45f * p * p;
                int sz = k == 0 ? 3 : 2;
                if (k == 0) dot(g, x, y, 4.2f, argb(fade * 0.16f, rgb));
                dot(g, x, y, sz * 0.6f, argb(fade * (1f - k * 0.3f), rgb));
            }
        }
    }

    static void bursts(GuiGraphicsExtractor g, int w, int h, long t, int off, int iv, float radius, int count, int seedBase, int modeKind) {
        long endAt = animMs - 900;
        long j0 = Math.max(0, (t - 1400 - off) / iv);
        for (long j = j0; ; j++) {
            long st = j * iv + off;
            if (st > t || st > endAt) break;
            int seed = seedBase + (int) j;
            float x = w * (0.08f + 0.84f * rnd(seed, 5)), y = h * (0.12f + 0.6f * rnd(seed, 6));
            int mode = modeKind == 0 ? 0 : (seed % 3 == 0 ? 1 : seed % 3 == 1 ? 0 : 2);
            burst(g, x, y, t - st, seed, radius, count, mode);
        }
    }

    static void bigText(GuiGraphicsExtractor g, Font font, String text, float cx, float y, float scale, int color) {
        var m = g.pose();
        m.pushMatrix();
        m.translate(cx - font.width(text) * scale / 2f, y);
        m.scale(scale, scale);
        g.text(font, text, 0, 0, color, true);
        m.popMatrix();
    }

    static void rainbowText(GuiGraphicsExtractor g, Font font, String text, float cx, float y, float scale, long t) {
        float x0 = cx - font.width(text) * scale / 2f;
        var m = g.pose();
        for (int i = 0; i < text.length(); i++) {
            String ch = text.substring(i, i + 1);
            float bob = (float) Math.sin(t / 130.0 + i * 0.6) * 4f;
            m.pushMatrix();
            m.translate(x0 + font.width(text.substring(0, i)) * scale, y + bob);
            m.scale(scale, scale);
            g.text(font, ch, 0, 0, 0xFF000000 | hue(t / 600f + i * 0.07f), true);
            m.popMatrix();
        }
    }

    static float easeOutBack(float x) {
        x = clamp01(x);
        float c1 = 1.70158f, c3 = c1 + 1f, u = x - 1f;
        return 1f + c3 * u * u * u + c1 * u * u;
    }

    static void drawSlot(GuiGraphicsExtractor g, Font font, int w, int h, long t) {
        if (slotMode == 0) { drawSlotMachine(g, font, w, h, t); return; }
        float in = clamp01(t / 500f), out = t > slotTotal - 600 ? clamp01((slotTotal - t) / 600f) : 1f;
        float k = Math.min(in, out);
        g.fill(0, 0, w, h, argb(0.42f * k, 0x000010));
        if (t < slotRoll) {
            if (slotMode == 1) drawCoinflip(g, font, w, h, t, k);
            else if (slotMode == 2) drawRoyale(g, font, w, h, t, k);
            else if (slotMode >= 3 && slotMode <= 6) drawRace(g, font, w, h, t, k, slotMode - 3);
            else if (slotMode == 7) drawTug(g, font, w, h, t, k);
            else if (slotMode == 8) drawWheel(g, font, w, h, t, k);
            else if (slotMode >= 9 && slotMode <= 11) drawElim(g, font, w, h, t, k, slotMode - 9);
            else if (slotMode >= 12 && slotMode <= 14) drawRace(g, font, w, h, t, k, slotMode - 8);
            else if (slotMode == 15 || slotMode == 16) drawElim(g, font, w, h, t, k, slotMode - 12);
            else if (slotMode == 18) drawLive(g, font, w, h, t, k);
            else drawChess(g, font, w, h, t, k);
        } else drawWinnerFx(g, font, w, h, t, k);
    }

    static BufferedImage duckCache;
    static BufferedImage duckImg() {
        if (duckCache == null) { try { duckCache = ImageIO.read(new ByteArrayInputStream(Base64.getDecoder().decode(SKIN_B64))); } catch (Throwable e) { } }
        return duckCache;
    }
    static final Map<String, List<Part>> dancerCache = new HashMap<>();

    static List<Part> dancerParts(String name) {
        String key = name == null ? "" : name.toLowerCase(Locale.ROOT);
        BufferedImage img = skinImg.get(key);
        boolean slim = skinSlim.contains(key);
        String ck = key;
        if (img == null) { img = duckImg(); slim = true; ck = "#duck"; if (name != null) skinRequest(name); }
        if (img == null) return null;
        List<Part> l = dancerCache.get(ck);
        if (l == null) {
            int aw = slim ? 3 : 4;
            boolean modern = img.getHeight() >= 64;
            l = new ArrayList<>();
            l.add(skinPart(img, -4, 20, -2, 4, 12, 4, 0, 16, 0, 32, false));
            l.add(modern ? skinPart(img, 0, 20, -2, 4, 12, 4, 16, 48, 0, 48, false) : skinPart(img, 0, 20, -2, 4, 12, 4, 0, 16, 0, 32, false));
            l.add(skinPart(img, -4, 8, -2, 8, 12, 4, 16, 16, 16, 32, false));
            l.add(skinPart(img, -4 - aw, 8, -2, aw, 12, 4, 40, 16, 40, 32, false));
            l.add(modern ? skinPart(img, 4, 8, -2, aw, 12, 4, 32, 48, 48, 48, false) : skinPart(img, 4, 8, -2, aw, 12, 4, 40, 16, 40, 32, false));
            l.add(skinPart(img, -4, 0, -4, 8, 8, 8, 0, 0, 32, 0, false));
            dancerCache.put(ck, l);
        }
        return l;
    }

    /** The winner's real skin doing the Griddy: hopping, legs swaying, arms flapping alternately. */
    static void drawDancer(GuiGraphicsExtractor g, String name, float cx, float feetY, float S, long t, double phase, float amp, float k) {
        List<Part> ps = dancerParts(name);
        if (ps == null || ps.size() < 6) return;
        double b = t / 1000.0 * 2 * Math.PI * 2.3 + phase;
        float hopS = (float) Math.abs(Math.sin(b)) * 3.5f * amp * S;
        double sway = Math.sin(b) * 0.08 * amp;
        ellipse(g, cx, feetY + 3, 14f * S * (1f - hopS / (40f * S)), 2.4f * S, argb(0.28f * k, 0x000000));
        dot(g, cx, feetY - 16f * S, 36f * S, argb(0.08f * k, hue(t / 1500f)));
        double sb = Math.sin(b);
        double[] ang = {0.20 + 0.22 * sb * amp, -0.20 + 0.22 * sb * amp, 0.0, 0.9 + 0.95 * sb * amp, -(0.9 - 0.95 * sb * amp), 0.22 * Math.sin(2 * b) * amp};
        int[][] piv = {{-2, 20}, {2, 20}, {0, 20}, {-6, 9}, {6, 9}, {0, 8}};
        var m = g.pose();
        m.pushMatrix();
        m.translate(0f, -hopS);
        m.translate(cx, feetY);
        m.rotate((float) sway);
        m.translate(-cx, -feetY);
        final int sub = 2;
        for (int pi = 0; pi < 6; pi++) {
            Part p = ps.get(pi);
            float px = cx + piv[pi][0] * S, py = feetY + (piv[pi][1] - 32) * S;
            m.pushMatrix();
            m.translate(px, py);
            m.rotate((float) ang[pi]);
            m.translate(-px, -py);
            ssBegin(g, 3);
            for (int j = 0; j < p.h; j++) for (int i = 0; i < p.w; i++) {
                if ((p.front[j][i] >>> 24) < 128) continue;
                for (int sj = 0; sj < sub; sj++) for (int si = 0; si < sub; si++) {
                    int col = smoothTexel(p.front, i, j, p.w, p.h, (si + 0.5f) / sub, (sj + 0.5f) / sub);
                    int x1 = Math.round((cx + (p.ox + i + (float) si / sub) * S) * 3), x2 = Math.round((cx + (p.ox + i + (float) (si + 1) / sub) * S) * 3);
                    int y1 = Math.round((feetY + (p.oy + j + (float) sj / sub - 32) * S) * 3), y2 = Math.round((feetY + (p.oy + j + (float) (sj + 1) / sub - 32) * S) * 3);
                    g.fill(x1, y1, Math.max(x2, x1 + 1), Math.max(y2, y1 + 1), col);
                }
            }
            ssEnd(g);
            m.popMatrix();
        }
        m.popMatrix();
    }

    // ===== live chat game: the chat spams !boost to push its rocket =====
    static boolean liveActive = false, liveBots = false;
    static long liveStart = 0, liveLastTick = 0;
    static final long LIVE_MS = 45000;
    static final Map<String, Double> liveProg = new LinkedHashMap<>();
    static final Map<String, Long> liveLast = new HashMap<>();
    static final Map<String, String> liveKeys = new HashMap<>();

    static void startLive(List<String> names) {
        Collections.shuffle(names, RNG);
        slotNames = names; slotWinner = ""; slotPrize = gwPrize; slotMode = 18; slotWinIdx = -1;
        liveProg.clear(); liveLast.clear(); liveKeys.clear();
        for (String n : names) { liveProg.put(n, 0.0); liveKeys.put(n.toLowerCase(Locale.ROOT), n); skinRequest(n); }
        slotStart = System.currentTimeMillis(); slotLastIdx = -1; slotLanded = false; slotActive = true;
        pendingWin = null;
        slotRoll = Long.MAX_VALUE / 4; slotTotal = Long.MAX_VALUE / 2;
        liveActive = true; liveStart = slotStart; liveLastTick = slotStart;
        info("CHAT RACE! Type !boost (Twitch) or whisper \"boost\" to me");
    }

    static void liveBoost(String name) {
        if (!liveActive || name == null) return;
        String nm = liveKeys.get(name.toLowerCase(Locale.ROOT));
        if (nm == null) return;
        long now = System.currentTimeMillis();
        Long last = liveLast.get(nm);
        if (last != null && now - last < 380) return;
        liveLast.put(nm, now);
        liveProg.merge(nm, 0.02, Double::sum);
    }

    static void liveTick() {
        if (!liveActive) return;
        long now = System.currentTimeMillis();
        double dt = Math.min(0.2, (now - liveLastTick) / 1000.0);
        liveLastTick = now;
        for (String n : slotNames) {
            if (liveBots && RNG.nextDouble() < 0.05 + 0.1 * Math.abs(Math.sin(n.hashCode()))) liveBoost(n);
            liveProg.merge(n, dt * 0.004 * RNG.nextDouble(), Double::sum);
        }
        String best = null; double bp = -1;
        for (Map.Entry<String, Double> e : liveProg.entrySet()) if (e.getValue() > bp) { bp = e.getValue(); best = e.getKey(); }
        if (best != null && (bp >= 1.0 || now - liveStart >= LIVE_MS)) finishLive(best, now);
    }

    static void finishLive(String win, long now) {
        liveActive = false;
        slotWinner = win; slotWinIdx = slotNames.indexOf(win);
        slotRoll = now - slotStart + 700;
        slotTotal = slotRoll + 4500;
        gwLast = win + " won " + gwPrize;
        gwHistory.addFirst(win + " - " + gwPrize);
        while (gwHistory.size() > 8) gwHistory.removeLast();
        info("Giveaway winner: " + win);
    }

    static void drawLive(GuiGraphicsExtractor g, Font font, int w, int h, long t, float k) {
        float cx = w / 2f;
        bigText(g, font, "CHAT RACE", cx, h * 0.04f, fit(font, "CHAT RACE", 3f, w * 0.8f), 0xFFFFD34D);
        boolean blink = ((t / 450) & 1) == 0;
        String cmd = "SPAM  !boost  TO RACE!";
        bigText(g, font, cmd, cx, h * 0.115f, fit(font, cmd, 1.8f, w * 0.8f), blink ? 0xFFFFFFFF : 0xFFFFD34D);
        String tl = "Time left " + mmss(LIVE_MS - t);
        g.text(font, tl, (int) (cx - font.width(tl) / 2f), (int) (h * 0.185f), 0xFFFFFFFF, true);
        List<String> top = new ArrayList<>(liveProg.keySet());
        top.sort((a2, b2) -> Double.compare(liveProg.get(b2), liveProg.get(a2)));
        int n = Math.min(10, top.size());
        List<String> lane = new ArrayList<>(top.subList(0, n));
        Collections.sort(lane, String.CASE_INSENSITIVE_ORDER);
        float ax0 = w * 0.2f, ax1 = w * 0.86f;
        float laneH = Math.min(26f, h * 0.58f / Math.max(1, n));
        float y0 = h * 0.24f;
        for (int i = 0; i < n; i++) {
            float ly = y0 + i * laneH;
            rrect(g, (int) ax0 - 10, (int) ly, (int) (ax1 - ax0) + 40, (int) laneH - 2, 6, argb(0.5f * k, (i & 1) == 0 ? 0x1A1F3A : 0x232A4A));
        }
        int fx = (int) ax1 + 12;
        for (int yy = (int) y0, r = 0; yy < y0 + laneH * n - 2; yy += 4, r++) {
            g.fill(fx, yy, fx + 4, yy + 4, (r & 1) == 0 ? 0xFFFFFFFF : 0xFF222222);
            g.fill(fx + 4, yy, fx + 8, yy + 4, (r & 1) == 0 ? 0xFF222222 : 0xFFFFFFFF);
        }
        long now = System.currentTimeMillis();
        for (int i = 0; i < n; i++) {
            String nm = lane.get(i);
            float ly = y0 + i * laneH + (laneH - 2) / 2f;
            double p = Math.min(1.0, liveProg.get(nm));
            float x = (float) (ax0 + p * (ax1 - ax0));
            Long lb = liveLast.get(nm);
            boolean boosted = lb != null && now - lb < 350;
            String tn = trunc(nm, 10);
            g.text(font, tn, (int) (ax0 - 14 - font.width(tn)), (int) ly - 4, 0xFFFFFFFF, true);
            spriteName = nm;
            drawRocket(g, x, ly, hue(i / (float) Math.max(1, n)), t, boosted || (t / 120 + i) % 5 == 0);
            String pc = (int) (p * 100) + "%";
            g.text(font, pc, fx + 12, (int) ly - 4, 0xFFFFD34D, true);
        }
        String me = Minecraft.getInstance().player == null ? "me" : Minecraft.getInstance().player.getName().getString();
        String how = (twRun ? "Twitch: type !boost    " : "") + "In game: /msg " + me + " boost";
        String cnt = slotNames.size() + " racers";
        g.text(font, how, (int) (cx - font.width(how) / 2f), (int) (h * 0.9f), 0xFFE0E0E0, true);
        g.text(font, cnt, (int) (cx - font.width(cnt) / 2f), (int) (h * 0.9f) + 11, 0xFFB0B0B0, true);
    }

    static void drawWinnerFx(GuiGraphicsExtractor g, Font font, int w, int h, long t, float k) {
        long ct = t - slotRoll;
        float cx = w / 2f;
        if (!slotLanded) {
            slotLanded = true;
            play(SimpleSoundInstance.forUI(SoundEvents.PLAYER_LEVELUP, 1f));
        }
        if (ct < 350) g.fill(0, 0, w, h, argb(0.5f * (1f - ct / 350f), 0xFFFFFF));
        for (int j = 0; j < 8; j++) burst(g, w * (0.12f + 0.76f * rnd(j, 5)), h * (0.1f + 0.6f * rnd(j, 6)), ct - j * 350L, 700 + j, 110f, 34, j % 3 == 0 ? 1 : 0);
        for (int i = 0; i < 90; i++) {
            float x = rnd(i, 1) * w + (float) Math.sin(t / 400.0 + i) * 12f;
            float y = (t * (0.05f + 0.07f * rnd(i, 2)) + rnd(i, 4) * h * 2) % (h + 12) - 6;
            int sz = 2 + (int) (rnd(i, 8) * 3);
            dot(g, x, y, sz * 0.7f, argb(k, hue(rnd(i, 3))));
        }
        float pop = Math.max(0.05f, easeOutBack(clamp01(ct / 600f)));
        float ty = h * 0.34f;
                float ds = Math.min(3.4f, h * 0.34f / 32f);
        float damp = Math.min(1.25f, 0.55f + ct / 2500f);
        drawDancer(g, slotWinner, w * 0.15f, h * 0.88f, ds, t, 0.0, damp, k);
        drawDancer(g, slotWinner, w * 0.85f, h * 0.88f, ds, t, Math.PI, damp, k);
        bigText(g, font, "GRIDDY TIME!", cx, h * 0.8f, 1.6f * (1f + 0.1f * (float) Math.sin(t / 110.0)), 0xFF000000 | hue(t / 800f));
        bigText(g, font, "WINNER!", cx, ty, 3f * pop, 0xFFFFD34D);
        rainbowText(g, font, slotWinner, cx, ty + 34f, Math.max(0.1f, fit(font, slotWinner, 5f * pop, w * 0.56f)), t);
        String pz = "Prize: " + trunc(slotPrize, 40);
        g.text(font, pz, (int) (cx - font.width(pz) / 2f), (int) (ty + 34f + 9f * Math.max(0.1f, fit(font, slotWinner, 5f * pop, w * 0.56f)) + 12f), 0xFFFFFFFF, true);
    }

    static void drawCoinflip(GuiGraphicsExtractor g, Font font, int w, int h, long t, float k) {
        int m = cfMatches.size();
        float cx = w / 2f, cy = h * 0.5f;
        bigText(g, font, "COINFLIP", cx, h * 0.07f, fit(font, "COINFLIP", 3f, w * 0.8f), 0xFFFFD34D);
        if (m == 0) return;
        int idx = 0;
        for (int i = 0; i < m; i++) if (t >= cfStart[i]) idx = i;
        String[] mt = cfMatches.get(idx);
        long lt = Math.max(0, t - cfStart[idx]);
        float p = clamp01(lt / (float) cfDur[idx]);
        boolean bWins = mt[2].equals(mt[1]);
        float spinP = clamp01(p / 0.78f);
        float eased = 1f - (float) Math.pow(1f - spinP, 3);
        float turns = 6f + (bWins ? 0.5f : 0f);
        float cosA = (float) Math.cos(eased * turns * 6.2832f);
        float arc = (float) Math.sin(spinP * Math.PI) * 70f;
        float R = Math.min(w, h) * 0.13f;
        float ccy = cy - arc;
        float f = Math.abs(cosA);
        ellipse(g, cx, cy + R + 10, R * (1f - 0.35f * arc / 70f), R * 0.16f, argb(0.35f, 0x000000));
        ellipse(g, cx, ccy, Math.max(2f, R * f + 3f), R + 3f, 0xFFB8860B);
        ellipse(g, cx, ccy, Math.max(1f, R * f), R, 0xFFFFD34D);
        ellipse(g, cx, ccy, Math.max(1f, R * f * 0.82f), R * 0.82f, 0xFFF5C02E);
        String face = cosA >= 0 ? mt[0] : mt[1];
        if (f > 0.12f) {
            float sc = fit(font, face, 1.8f, R * 1.5f);
            var pm = g.pose();
            pm.pushMatrix();
            pm.translate(cx, ccy);
            pm.scale(sc * f, sc);
            g.text(font, face, -font.width(face) / 2, -4, 0xFF5A3A00, false);
            pm.popMatrix();
        }
        boolean shown = p > 0.82f;
        float sx = w * 0.27f;
        face(g, mt[0], cx - sx, cy - 30f, 20);
        face(g, mt[1], cx + sx, cy - 30f, 20);
        float sa = fit(font, mt[0], 2.2f, w * 0.22f), sb = fit(font, mt[1], 2.2f, w * 0.22f);
        bigText(g, font, mt[0], cx - sx, cy - 4f * sa, sa, shown ? (bWins ? argb(0.35f, 0xFFFFFF) : 0xFFFFD34D) : 0xFFFFFFFF);
        bigText(g, font, mt[1], cx + sx, cy - 4f * sb, sb, shown ? (bWins ? 0xFFFFD34D : argb(0.35f, 0xFFFFFF)) : 0xFFFFFFFF);
        int done = 0;
        for (int i = 0; i < m; i++) if (t >= cfStart[i] + cfDur[i]) done++;
        int remaining = slotNames.size() - done;
        String info = (idx == m - 1 ? "FINAL" : "Round " + mt[3]) + "  -  " + remaining + " left";
        g.text(font, info, (int) (cx - font.width(info) / 2f), (int) (cy + R + 34), 0xFFFFFFFF, true);
    }

    static void drawHorse(GuiGraphicsExtractor g, float x, float y, int rgb, double ph) {
        int body = 0xFF000000 | rgb;
        for (int i = 0; i < 4; i++) {
            float lx = x + (i < 2 ? -6f : 5f) + (i % 2 == 0 ? -1.5f : 1.5f);
            float d = (float) Math.sin(ph + (i % 2 == 0 ? 0 : Math.PI)) * 3f;
            fillf(g, (lx + d), y + 3, (lx + d) + 2, y + 9, 0xFF3A2A1A);
        }
        ellipse(g, x, y, 10f, 5.5f, body);
        dot(g, x + 9, y - 5, 3.6f, body);
        ellipse(g, x + 13, y - 4, 3.5f, 2f, body);
        dot(g, x - 10, y - 1, 2.6f, 0xFF2A1A10);
        face(g, spriteName, x + 1, y - 11, 9);
        fillf(g, x + 10, y - 7, x + 11, y - 6, 0xFF000000);
    }

    static void drawBoat(GuiGraphicsExtractor g, float x, float y0, int rgb, long t) {
        float y = y0 + (float) Math.sin(t / 200.0 + x * 0.05) * 1.3f;
        rrect(g, (int) x - 13, (int) y - 1, 26, 7, 3, 0xFF7A4A2A);
        rrect(g, (int) x - 12, (int) y - 1, 24, 3, 1, 0xFF000000 | rgb);
        face(g, spriteName, x - 5, y - 8, 9);
        fillf(g, x + 3, y - 16, x + 4, y - 1, 0xFFDDDDDD);
        for (int r = 0; r < 12; r++) fillf(g, x + 5, y - 15 + r, x + 6 + (r * 0.9f), y - 14 + r, 0xFFF4F4F4);
        for (int i = 0; i < 4; i++) dot(g, x - 14 - i * 5, y + 6 + (float) Math.sin(t / 150.0 + i) * 1.2f, 1.9f - i * 0.4f, argb(0.5f, 0xFFFFFF));
    }

    static void drawRace(GuiGraphicsExtractor g, Font font, int w, int h, long t, float k, int kind) {
        int n = raceNames.size();
        float cx = w / 2f;
        String title = RACE_TITLES[kind];
        bigText(g, font, title, cx, h * 0.06f, fit(font, title, 3f, w * 0.8f), 0xFFFFD34D);
        float ax0 = w * 0.2f, ax1 = w * 0.9f, top = h * 0.2f, bottom = h * 0.8f;
        float laneH = Math.min(34f, (bottom - top) / Math.max(1, n));
        float y0 = (h - laneH * n) / 2f + 6f;
        long rt = t - 1500;
        // countdown
        if (rt < 0) {
            int c = 3 - (int) (t / 500);
            String cs = c > 0 ? String.valueOf(c) : "GO!";
            bigText(g, font, cs, cx, h * 0.12f, 3.5f, 0xFFFFFFFF);
        }
        for (int i = 0; i < n; i++) {
            float ly = y0 + i * laneH;
            int lc = kind == 4 ? ((i & 1) == 0 ? 0x3A3A44 : 0x46464F) : kind == 5 ? ((i & 1) == 0 ? 0x4A6A2A : 0x58783A) : kind == 6 ? ((i & 1) == 0 ? 0x2A4A7A : 0x335A8C) : kind == 1 ? ((i & 1) == 0 ? 0x1E5A8A : 0x24699E) : kind == 2 ? ((i & 1) == 0 ? 0x1A1F3A : 0x232A4A) : kind == 3 ? ((i & 1) == 0 ? 0x2A6A8A : 0x327A9C) : ((i & 1) == 0 ? 0x3A5A2A : 0x4A6A34);
            rrect(g, (int) ax0 - 10, (int) ly, (int) (ax1 - ax0) + 24, (int) laneH - 3, 7, argb(0.55f * k, lc));
        }
        // finish line (checkered)
        int fx = (int) ax1 + 8;
        for (int yy = (int) y0, r = 0; yy < y0 + laneH * n - 3; yy += 4, r++) {
            g.fill(fx, yy, fx + 4, yy + 4, (r & 1) == 0 ? 0xFFFFFFFF : 0xFF222222);
            g.fill(fx + 4, yy, fx + 8, yy + 4, (r & 1) == 0 ? 0xFF222222 : 0xFFFFFFFF);
        }
        for (int i = 0; i < n; i++) {
            float ly = y0 + i * laneH + (laneH - 3) / 2f;
            double u = rt <= 0 ? 0 : Math.min(1.0, rt / raceT[i]);
            double pos = Math.max(0.0, Math.min(1.0, Math.pow(u, raceE[i]) + 0.025 * Math.sin(u * 18.85 + racePh[i]) * (1.0 - u)));
            float x = (float) (ax0 + pos * (ax1 - ax0));
            int rgb = hue(i / (float) Math.max(1, n));
            String nm = trunc(raceNames.get(i), 10);
            g.text(font, nm, (int) (ax0 - 14 - font.width(nm)), (int) ly - 4, 0xFFFFFFFF, true);
            spriteName = raceNames.get(i);
            if (kind == 1) drawBoat(g, x, ly + 2f, rgb, t);
            else if (kind == 2) drawRocket(g, x, ly + 2f, rgb, t, u > 0 && u < 1);
            else if (kind == 3) drawDuck(g, x, ly + 2f, rgb, t);
            else if (kind == 4) drawCar(g, x, ly + 2f, rgb, t);
            else if (kind == 5) drawSnail(g, x, ly + 2f, rgb, t);
            else if (kind == 6) drawElytra(g, x, ly + 1f, rgb, t);
            else {
                if (u > 0 && u < 1) for (int q = 0; q < 3; q++) dot(g, x - 14 - q * 5, ly + 8 - q, 2.2f - q * 0.5f, argb(0.4f, 0xC8B89A));
                drawHorse(g, x, ly, rgb, rt / 70.0 + i);
            }
            if (u >= 1.0) {
                int rank = 1;
                for (int j = 0; j < n; j++) if (raceT[j] < raceT[i]) rank++;
                String rs = rank + (rank == 1 ? "st" : rank == 2 ? "nd" : rank == 3 ? "rd" : "th");
                g.text(font, rs, fx + 12, (int) ly - 4, rank == 1 ? 0xFFFFD34D : 0xFFFFFFFF, true);
            }
        }
        if (slotNames.size() > n) {
            String note = n + " random finalists out of " + slotNames.size();
            g.text(font, note, (int) (cx - font.width(note) / 2f), (int) (y0 + laneH * n + 8), 0xFFB0B0B0, true);
        }
    }

    // ===== skins of other players (downloaded from Mojang in the background) =====
    static final java.util.concurrent.ConcurrentHashMap<String, BufferedImage> skinImg = new java.util.concurrent.ConcurrentHashMap<>();
    static final Set<String> skinSeen = java.util.concurrent.ConcurrentHashMap.newKeySet();
    static final java.util.concurrent.ExecutorService skinPool = java.util.concurrent.Executors.newFixedThreadPool(3, r -> { Thread th = new Thread(r, "dawnpay-skin"); th.setDaemon(true); return th; });
    static String spriteName = "";
    static final Set<String> skinSlim = java.util.concurrent.ConcurrentHashMap.newKeySet();

    static String httpGet(String url) throws Exception {
        java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
        c.setConnectTimeout(6000); c.setReadTimeout(8000);
        c.setRequestProperty("User-Agent", "DawnPay");
        if (c.getResponseCode() != 200) return null;
        try (java.io.InputStream in = c.getInputStream()) { return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8); }
    }

    static void skinRequest(String name) {
        if (name == null || !name.matches("[A-Za-z0-9_]{1,16}")) return;
        String key = name.toLowerCase(Locale.ROOT);
        if (!skinSeen.add(key)) return;
        skinPool.execute(() -> {
            try {
                String a = httpGet("https://api.mojang.com/users/profiles/minecraft/" + name);
                if (a == null) return;
                String id = JsonParser.parseString(a).getAsJsonObject().get("id").getAsString();
                String b = httpGet("https://sessionserver.mojang.com/session/minecraft/profile/" + id);
                if (b == null) return;
                String val = JsonParser.parseString(b).getAsJsonObject().getAsJsonArray("properties").get(0).getAsJsonObject().get("value").getAsString();
                String json = new String(Base64.getDecoder().decode(val), java.nio.charset.StandardCharsets.UTF_8);
                JsonObject skObj = JsonParser.parseString(json).getAsJsonObject().getAsJsonObject("textures").getAsJsonObject("SKIN");
                String url = skObj.get("url").getAsString();
                if (skObj.has("metadata") && skObj.getAsJsonObject("metadata").has("model") && skObj.getAsJsonObject("metadata").get("model").getAsString().equals("slim")) skinSlim.add(key);
                java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
                c.setConnectTimeout(6000); c.setReadTimeout(8000);
                try (java.io.InputStream in = c.getInputStream()) {
                    BufferedImage img = ImageIO.read(in);
                    if (img != null && img.getWidth() >= 64 && img.getHeight() >= 16) skinImg.put(key, img);
                }
            } catch (Throwable ignored) { }
        });
    }

    static int faceTexel(BufferedImage img, int ix, int iy) {
        ix = Math.max(0, Math.min(7, ix)); iy = Math.max(0, Math.min(7, iy));
        int c = img.getRGB(8 + ix, 8 + iy) | 0xFF000000;
        if (img.getWidth() >= 64 && img.getHeight() >= 16) {
            int hc = img.getRGB(40 + ix, 8 + iy);
            if ((hc >>> 24) >= 128) c = hc | 0xFF000000;
        }
        return c;
    }

    static int mix4(int c00, int c10, int c01, int c11, float fx, float fy) {
        int out = 0xFF000000;
        for (int sh = 0; sh <= 16; sh += 8) {
            float a = (c00 >> sh & 255) * (1 - fx) + (c10 >> sh & 255) * fx;
            float b = (c01 >> sh & 255) * (1 - fx) + (c11 >> sh & 255) * fx;
            out |= (int) (a * (1 - fy) + b * fy) << sh;
        }
        return out;
    }

    /** Draws the head (face + hat layer) of a player, centred at cx/cy, size x size pixels: smooth and with rounded corners. */
    static void face(GuiGraphicsExtractor g, String name, float cx, float cy, int size) {
        if (size < 3) return;
        int x0 = (int) (cx - size / 2f), y0 = (int) (cy - size / 2f);
        int rad = Math.max(1, size / 6);
        BufferedImage img = name == null ? null : skinImg.get(name.toLowerCase(Locale.ROOT));
        rrect(g, x0 - 1, y0 - 1, size + 2, size + 2, rad + 1, 0xFF101010);
        if (img == null) {
            if (name != null) skinRequest(name);
            int c = 0xFF000000 | hue((name == null ? 0 : Math.floorMod(name.hashCode(), 360)) / 360f);
            rrect(g, x0, y0, size, size, rad, c);
            return;
        }
        int N = size >= 12 ? 16 : 8;
        float cell = size / (float) N;
        ssBegin(g, 3);
        for (int cj = 0; cj < N; cj++) for (int ci = 0; ci < N; ci++) {
            float mx = (ci + 0.5f) * cell, my = (cj + 0.5f) * cell;
            float ddx = Math.max(0f, Math.max(rad - mx, mx - (size - rad))), ddy = Math.max(0f, Math.max(rad - my, my - (size - rad)));
            if (ddx * ddx + ddy * ddy > rad * rad) continue;
            int col;
            if (N == 16) {
                float u = (ci + 0.5f) / N * 8f - 0.5f, v = (cj + 0.5f) / N * 8f - 0.5f;
                int ix = (int) Math.floor(u), iy = (int) Math.floor(v);
                col = mix4(faceTexel(img, ix, iy), faceTexel(img, ix + 1, iy), faceTexel(img, ix, iy + 1), faceTexel(img, ix + 1, iy + 1), u - ix, v - iy);
            } else col = faceTexel(img, ci, cj);
            int ax = Math.round((x0 + ci * cell) * 3), ay = Math.round((y0 + cj * cell) * 3);
            int bx = Math.round((x0 + (ci + 1) * cell) * 3), by = Math.round((y0 + (cj + 1) * cell) * 3);
            g.fill(ax, ay, bx, by, col);
        }
        ssEnd(g);
    }

    // ===== chess (full rules except castling and en passant; pawns promote to queens) =====
    static int[] chMoves = new int[0];
    static int chPlies = 0, chTick = -1;
    static boolean chMate = false, chWinnerWhite = true;
    static String chWhite = "", chBlack = "";
    static long chPace = 300;
    static final int[] CH_VAL = {0, 1, 3, 3, 5, 9, 0};
    static final int[] KN = {-17, -15, -10, -6, 6, 10, 15, 17};

    static int[] chStart() {
        int[] b = new int[64];
        int[] back = {4, 2, 3, 5, 6, 3, 2, 4};
        for (int c = 0; c < 8; c++) { b[c] = -back[c]; b[8 + c] = -1; b[48 + c] = 1; b[56 + c] = back[c]; }
        return b;
    }

    static void chPseudo(int[] b, int side, List<int[]> out) {
        for (int sq = 0; sq < 64; sq++) {
            int p = b[sq];
            if (p == 0 || (p > 0) != (side > 0)) continue;
            int r = sq / 8, c = sq % 8, ap = Math.abs(p);
            if (ap == 1) {
                int dr = side > 0 ? -1 : 1, nr = r + dr;
                if (nr < 0 || nr > 7) continue;
                if (b[nr * 8 + c] == 0) {
                    out.add(new int[]{sq, nr * 8 + c});
                    int sr = side > 0 ? 6 : 1;
                    if (r == sr && b[(r + 2 * dr) * 8 + c] == 0) out.add(new int[]{sq, (r + 2 * dr) * 8 + c});
                }
                for (int dc = -1; dc <= 1; dc += 2) {
                    int nc = c + dc;
                    if (nc < 0 || nc > 7) continue;
                    int t2 = b[nr * 8 + nc];
                    if (t2 != 0 && (t2 > 0) != (side > 0)) out.add(new int[]{sq, nr * 8 + nc});
                }
            } else if (ap == 2) {
                int[][] d = {{-2, -1}, {-2, 1}, {-1, -2}, {-1, 2}, {1, -2}, {1, 2}, {2, -1}, {2, 1}};
                for (int[] q : d) {
                    int nr = r + q[0], nc = c + q[1];
                    if (nr < 0 || nr > 7 || nc < 0 || nc > 7) continue;
                    int t2 = b[nr * 8 + nc];
                    if (t2 == 0 || (t2 > 0) != (side > 0)) out.add(new int[]{sq, nr * 8 + nc});
                }
            } else if (ap == 6) {
                for (int dr = -1; dr <= 1; dr++) for (int dc = -1; dc <= 1; dc++) {
                    if (dr == 0 && dc == 0) continue;
                    int nr = r + dr, nc = c + dc;
                    if (nr < 0 || nr > 7 || nc < 0 || nc > 7) continue;
                    int t2 = b[nr * 8 + nc];
                    if (t2 == 0 || (t2 > 0) != (side > 0)) out.add(new int[]{sq, nr * 8 + nc});
                }
            } else {
                int[][] dirs = ap == 3 ? new int[][]{{-1, -1}, {-1, 1}, {1, -1}, {1, 1}} : ap == 4 ? new int[][]{{-1, 0}, {1, 0}, {0, -1}, {0, 1}} : new int[][]{{-1, -1}, {-1, 1}, {1, -1}, {1, 1}, {-1, 0}, {1, 0}, {0, -1}, {0, 1}};
                for (int[] q : dirs) {
                    int nr = r + q[0], nc = c + q[1];
                    while (nr >= 0 && nr < 8 && nc >= 0 && nc < 8) {
                        int t2 = b[nr * 8 + nc];
                        if (t2 == 0) out.add(new int[]{sq, nr * 8 + nc});
                        else { if ((t2 > 0) != (side > 0)) out.add(new int[]{sq, nr * 8 + nc}); break; }
                        nr += q[0]; nc += q[1];
                    }
                }
            }
        }
    }

    static void chApply(int[] b, int from, int to) {
        int p = b[from];
        if (Math.abs(p) == 1 && (to / 8 == 0 || to / 8 == 7)) p = 5 * (p > 0 ? 1 : -1);
        b[to] = p; b[from] = 0;
    }

    static boolean chInCheck(int[] b, int side) {
        int king = -1;
        for (int i = 0; i < 64; i++) if (b[i] == 6 * side) { king = i; break; }
        if (king < 0) return true;
        List<int[]> l = new ArrayList<>();
        chPseudo(b, -side, l);
        for (int[] m : l) if (m[1] == king) return true;
        return false;
    }

    static List<int[]> chLegal(int[] b, int side) {
        List<int[]> ps = new ArrayList<>(), out = new ArrayList<>();
        chPseudo(b, side, ps);
        for (int[] m : ps) {
            int[] c = b.clone();
            chApply(c, m[0], m[1]);
            if (!chInCheck(c, side)) out.add(m);
        }
        return out;
    }

    static int chMat(int[] b, int side) {
        int s2 = 0;
        for (int v : b) if (v != 0) s2 += (v > 0 ? 1 : -1) * CH_VAL[Math.abs(v)];
        return s2 * side;
    }

    static int[] chSmart(int[] b, int side) {
        List<int[]> ms = chLegal(b, side);
        int[] best = null; double bs = -1e9;
        for (int[] m : ms) {
            int[] c = b.clone();
            chApply(c, m[0], m[1]);
            List<int[]> rep = chLegal(c, -side);
            double sc;
            if (rep.isEmpty()) sc = chInCheck(c, -side) ? 1000 : -50;
            else {
                double worst = 1e9;
                for (int[] r : rep) {
                    int[] c2 = c.clone();
                    chApply(c2, r[0], r[1]);
                    worst = Math.min(worst, chMat(c2, side));
                }
                sc = worst;
                if (chInCheck(c, -side)) sc += 0.3;
            }
            sc += RNG.nextDouble() * 0.4;
            if (sc > bs) { bs = sc; best = m; }
        }
        return best;
    }

    static class ChGame { int[] mv = new int[0]; int n; boolean mate; }
    static class ChRound {
        List<String[]> matches = new ArrayList<>();   // {white, black, winner}
        int shown, before, after, maxPl;
        int[][] mv; int[] pl; boolean[] mate;
        long start, dur, pace; boolean big;
    }
    static final List<ChRound> chRounds = new ArrayList<>();
    static int chRoundSnd = -1;

    static int[] chCheap(int[] b, List<int[]> legal) {
        int[] best = null; double bs = -1;
        for (int[] m : legal) {
            double sc = RNG.nextDouble() * 0.5;
            int v = b[m[1]];
            if (v != 0) sc += CH_VAL[Math.abs(v)] * 2;
            if (sc > bs) { bs = sc; best = m; }
        }
        return best;
    }

    static ChGame chSim(boolean winnerWhite, boolean big) {
        ChGame best = null;
        int cap = big ? 150 : 20;
        int wside = winnerWhite ? 1 : -1;
        for (int attempt = 0; attempt < 4; attempt++) {
            int[] b = chStart();
            int[] mv = new int[cap * 2 + 2];
            int n = 0; boolean mate = false, ok = false; int side = 1;
            while (n < cap) {
                boolean wm = (side > 0) == winnerWhite;
                List<int[]> legal = chLegal(b, side);
                if (legal.isEmpty()) { mate = chInCheck(b, side); ok = mate && !wm; break; }
                int[] m = wm ? (big ? chSmart(b, side) : chCheap(b, legal)) : legal.get(RNG.nextInt(legal.size()));
                mv[n * 2] = m[0]; mv[n * 2 + 1] = m[1]; n++;
                chApply(b, m[0], m[1]);
                side = -side;
                if (big && n >= 36 && chMat(b, wside) >= 6) { ok = true; break; }
            }
            if (n >= cap && chMat(b, wside) >= (big ? 0 : 1)) ok = true;
            best = new ChGame(); best.mv = mv; best.n = n; best.mate = mate && ok;
            if (ok) break;
        }
        return best;
    }

    static void setupChess(List<String> names, String win) {
        chRounds.clear();
        chRoundSnd = -1; chTick = -1;
        List<String> cur = new ArrayList<>(names);
        Collections.shuffle(cur, RNG);
        cur.remove(win);
        cur.add(0, win);
        long acc = 0;
        while (cur.size() > 1) {
            ChRound R = new ChRound();
            R.before = cur.size();
            R.big = cur.size() == 2;
            List<String> next = new ArrayList<>();
            for (int i = 0; i + 1 < cur.size(); i += 2) {
                String x = cur.get(i), y = cur.get(i + 1);
                String wn = x.equals(win) ? x : y.equals(win) ? y : (RNG.nextBoolean() ? x : y);
                boolean xWhite = RNG.nextBoolean();
                R.matches.add(new String[]{xWhite ? x : y, xWhite ? y : x, wn});
                next.add(wn);
            }
            if (cur.size() % 2 == 1) next.add(cur.get(cur.size() - 1));
            R.after = next.size();
            if (!R.big && R.matches.size() > 1) {
                Collections.shuffle(R.matches, RNG);
                int wi = -1;
                for (int q = 0; q < R.matches.size(); q++) if (R.matches.get(q)[2].equals(win)) { wi = q; break; }
                int lim = Math.min(8, R.matches.size());
                if (wi >= lim) Collections.swap(R.matches, wi, RNG.nextInt(lim));
            }
            R.shown = R.big ? 1 : Math.min(8, R.matches.size());
            R.mv = new int[R.shown][]; R.pl = new int[R.shown]; R.mate = new boolean[R.shown];
            for (int i = 0; i < R.shown; i++) {
                String[] m = R.matches.get(i);
                ChGame gm = chSim(m[0].equals(m[2]), R.big);
                R.mv[i] = gm.mv; R.pl[i] = gm.n; R.mate[i] = gm.mate;
                R.maxPl = Math.max(R.maxPl, gm.n);
            }
            R.pace = R.big ? Math.max(130, Math.min(380, 16000 / Math.max(1, R.maxPl))) : 120;
            R.start = acc;
            R.dur = (R.big ? 1300 : 600) + R.maxPl * R.pace + (R.big ? 1400 : 1000);
            acc += R.dur;
            chRounds.add(R);
            cur = next;
        }
        slotRoll = Math.max(1500, acc);
    }

    // ---- chess piece shapes (drawn from simple rounded parts so they look like real pieces)
    static GuiGraphicsExtractor cg; static float cox, coy, csq, cex; static int ccol;

    static void cr(float x0, float y0, float x1, float y1) {
        fillf(cg, cox + x0 * csq - cex, coy + y0 * csq - cex, cox + x1 * csq + cex, coy + y1 * csq + cex, ccol);
    }
    static void cd(float x, float y, float r) { dot(cg, cox + x * csq, coy + y * csq, Math.max(0.6f, r * csq + cex), ccol); }
    static void ce(float x, float y, float rx, float ry) { ellipse(cg, cox + x * csq, coy + y * csq, Math.max(0.6f, rx * csq + cex), Math.max(0.6f, ry * csq + cex), ccol); }

    static void chShape(int type) {
        cr(0.22f, 0.80f, 0.78f, 0.90f); cr(0.30f, 0.73f, 0.70f, 0.80f);
        switch (type) {
            case 1:
                cr(0.40f, 0.50f, 0.60f, 0.74f); cr(0.34f, 0.48f, 0.66f, 0.54f); cd(0.5f, 0.35f, 0.14f);
                break;
            case 2:
                cr(0.34f, 0.40f, 0.70f, 0.76f); ce(0.46f, 0.32f, 0.20f, 0.13f); cr(0.18f, 0.34f, 0.40f, 0.46f); cr(0.52f, 0.14f, 0.62f, 0.26f); ce(0.64f, 0.42f, 0.10f, 0.18f);
                break;
            case 3:
                ce(0.5f, 0.57f, 0.16f, 0.20f); cr(0.38f, 0.66f, 0.62f, 0.74f); cd(0.5f, 0.30f, 0.12f); cd(0.5f, 0.15f, 0.05f);
                break;
            case 4:
                cr(0.32f, 0.38f, 0.68f, 0.74f); cr(0.26f, 0.28f, 0.74f, 0.38f);
                cr(0.26f, 0.15f, 0.38f, 0.28f); cr(0.44f, 0.15f, 0.56f, 0.28f); cr(0.62f, 0.15f, 0.74f, 0.28f);
                break;
            case 5:
                for (int i = 0; i < 6; i++) { float y1 = 0.74f - 0.07f * i, hw = 0.12f + 0.03f * i; cr(0.5f - hw, y1 - 0.07f, 0.5f + hw, y1); }
                cr(0.28f, 0.28f, 0.72f, 0.36f);
                cd(0.28f, 0.24f, 0.055f); cd(0.39f, 0.17f, 0.055f); cd(0.5f, 0.13f, 0.065f); cd(0.61f, 0.17f, 0.055f); cd(0.72f, 0.24f, 0.055f);
                break;
            default:
                for (int i = 0; i < 6; i++) { float y1 = 0.74f - 0.06f * i, hw = 0.12f + 0.025f * i; cr(0.5f - hw, y1 - 0.06f, 0.5f + hw, y1); }
                cr(0.32f, 0.28f, 0.68f, 0.38f);
                cr(0.46f, 0.04f, 0.54f, 0.28f); cr(0.37f, 0.10f, 0.63f, 0.17f);
        }
    }

    static void chPiece(GuiGraphicsExtractor g, int p, float x, float y, int sq) {
        cg = g; cox = x - sq / 2f; coy = y - sq / 2f; csq = sq;
        boolean white = p > 0;
        int type = Math.abs(p);
        if (sq >= 12) { cex = 1f; ccol = white ? 0xFF1A1A1A : 0xFFF0F0F0; chShape(type); }
        cex = 0f; ccol = white ? 0xFFFFFFFF : 0xFF2A2A2A;
        chShape(type);
        if (type == 2) { ccol = white ? 0xFF303030 : 0xFFE8E8E8; cr(0.40f, 0.30f, 0.46f, 0.36f); }
        if (type == 3) { ccol = white ? 0xFF404040 : 0xFFD0D0D0; cr(0.44f, 0.40f, 0.56f, 0.45f); }
    }

    static void drawChessBoard(GuiGraphicsExtractor g, int[] b, int bx, int by, int sq, int lastFrom, int lastTo, int movFrom, int movTo, float frac) {
        for (int r = 0; r < 8; r++) for (int c = 0; c < 8; c++) g.fill(bx + c * sq, by + r * sq, bx + c * sq + sq, by + r * sq + sq, ((r + c) & 1) == 0 ? 0xFFE8D8B0 : 0xFFB58863);
        if (lastFrom >= 0) {
            g.fill(bx + lastFrom % 8 * sq, by + lastFrom / 8 * sq, bx + lastFrom % 8 * sq + sq, by + lastFrom / 8 * sq + sq, 0x66FFE040);
            g.fill(bx + lastTo % 8 * sq, by + lastTo / 8 * sq, bx + lastTo % 8 * sq + sq, by + lastTo / 8 * sq + sq, 0x66FFE040);
        }
        for (int i = 0; i < 64; i++) {
            if (b[i] == 0 || i == movFrom) continue;
            chPiece(g, b[i], bx + i % 8 * sq + sq / 2f, by + i / 8 * sq + sq / 2f, sq);
        }
        if (movFrom >= 0) {
            float fx = bx + movFrom % 8 * sq + sq / 2f, fy = by + movFrom / 8 * sq + sq / 2f;
            float tx = bx + movTo % 8 * sq + sq / 2f, ty = by + movTo / 8 * sq + sq / 2f;
            float e = frac * frac * (3f - 2f * frac);
            chPiece(g, b[movFrom], fx + (tx - fx) * e, fy + (ty - fy) * e - (float) Math.sin(frac * Math.PI) * sq * 0.35f, sq);
        }
    }

    static void drawChess(GuiGraphicsExtractor g, Font font, int w, int h, long t, float k) {
        float cx = w / 2f;
        bigText(g, font, "CHESS TOURNAMENT", cx, h * 0.03f, fit(font, "CHESS TOURNAMENT", 2.4f, w * 0.8f), 0xFFFFD34D);
        if (chRounds.isEmpty()) return;
        int ri = 0;
        for (int i = 0; i < chRounds.size(); i++) if (t >= chRounds.get(i).start) ri = i;
        ChRound R = chRounds.get(ri);
        long tt = t - R.start;
        if (ri != chRoundSnd) { chRoundSnd = ri; play(SimpleSoundInstance.forUI(SoundEvents.EXPERIENCE_ORB_PICKUP, 1.2f)); }
        long intro = R.big ? 1300 : 600;
        long mt = tt - intro;
        boolean allDone = mt >= R.maxPl * R.pace;
        int left = allDone ? R.after : R.before;
        String rn = R.big ? "FINAL" : (R.before == 4 || R.before == 3) ? "SEMI-FINALS" : R.before <= 8 ? "QUARTER-FINALS" : "ROUND OF " + R.before;
        String sub = rn + "   -   " + left + " player" + (left == 1 ? "" : "s") + " left";
        bigText(g, font, sub, cx, h * 0.115f, fit(font, sub, 1.5f, w * 0.9f), 0xFFFFFFFF);
        if (R.big) {
            String[] m = R.matches.get(0);
            int sq = Math.max(10, (int) (Math.min(h * 0.62f, w * 0.5f) / 8f));
            int bx = (w - sq * 8) / 2, by = (int) (h * 0.2f);
            int pl = R.pl[0];
            int done = mt < 0 ? 0 : (int) Math.min(pl, mt / R.pace);
            float frac = (mt < 0 || done >= pl) ? 0f : (mt % R.pace) / (float) R.pace;
            int[] b = chStart();
            for (int i = 0; i < done; i++) chApply(b, R.mv[0][i * 2], R.mv[0][i * 2 + 1]);
            if (done != chTick) { chTick = done; if (done > 0) play(SimpleSoundInstance.forUI(SoundEvents.EXPERIENCE_ORB_PICKUP, 0.7f)); }
            rrect(g, bx - 4, by - 4, sq * 8 + 8, sq * 8 + 8, 6, argb(k, 0x2A1A0E));
            int lf = done > 0 ? R.mv[0][(done - 1) * 2] : -1, lt = done > 0 ? R.mv[0][(done - 1) * 2 + 1] : -1;
            int mf = -1, mto = -1;
            if (done < pl && mt >= 0) { mf = R.mv[0][done * 2]; mto = R.mv[0][done * 2 + 1]; }
            drawChessBoard(g, b, bx, by, sq, lf, lt, mf, mto, frac);
            boolean whiteToMove = done % 2 == 0;
            boolean over = mt >= 0 && done >= pl;
            for (int s2 = 0; s2 < 2; s2++) {
                float px = s2 == 0 ? bx - 38f : bx + sq * 8 + 38f;
                boolean turn = !over && (s2 == 0) == whiteToMove;
                boolean winnerSide = m[2].equals(m[s2]);
                rrect(g, (int) px - 32, by, 64, 58, 7, argb(0.55f * k, turn ? 0x3A3A10 : 0x101820));
                face(g, m[s2], px, by + 18, 24);
                String sn = trunc(m[s2], 10);
                g.text(font, sn, (int) (px - font.width(sn) / 2f), by + 34, over && winnerSide ? 0xFFFFD34D : 0xFFFFFFFF, true);
                String side2 = s2 == 0 ? "White" : "Black";
                g.text(font, side2, (int) (px - font.width(side2) / 2f), by + 45, turn ? 0xFFFFD34D : 0xFFA0A0A0, true);
            }
            String loser = m[2].equals(m[0]) ? m[1] : m[0];
            String st = over ? (R.mate[0] ? "CHECKMATE!" : loser + " resigns") : "Move " + (done + 1);
            bigText(g, font, st, cx, by + sq * 8 + 12f, fit(font, st, over ? 2.2f : 1.4f, w * 0.7f), over ? 0xFFFF6A6A : 0xFFFFFFFF);
            return;
        }
        int D = R.shown;
        float ax0 = w * 0.03f, ax1 = w * 0.97f, ay0 = h * 0.2f, ay1 = h * 0.9f;
        int bestCols = 1, bestSq = 0;
        for (int cols = 1; cols <= D; cols++) {
            int rows = (D + cols - 1) / cols;
            int sqq = (int) Math.min(((ax1 - ax0) / cols - 6) / 8f, ((ay1 - ay0) / rows - 22) / 8f);
            if (sqq > bestSq) { bestSq = sqq; bestCols = cols; }
        }
        int sq = Math.max(4, bestSq), cols = bestCols, rows = (D + cols - 1) / cols;
        float cellW = (ax1 - ax0) / cols, cellH = (ay1 - ay0) / rows;
        for (int i = 0; i < D; i++) {
            String[] m = R.matches.get(i);
            float ccx = ax0 + cellW * (i % cols + 0.5f);
            float top = ay0 + cellH * (i / cols) + (cellH - (sq * 8 + 20)) / 2f;
            int bx = (int) (ccx - sq * 4), by = (int) (top + 18);
            int pl = R.pl[i];
            int done = mt < 0 ? 0 : (int) Math.min(pl, mt / R.pace);
            float frac = (mt < 0 || done >= pl) ? 0f : (mt % R.pace) / (float) R.pace;
            int[] b = chStart();
            for (int q = 0; q < done; q++) chApply(b, R.mv[i][q * 2], R.mv[i][q * 2 + 1]);
            int lf = done > 0 ? R.mv[i][(done - 1) * 2] : -1, lt = done > 0 ? R.mv[i][(done - 1) * 2 + 1] : -1;
            int mf = -1, mto = -1;
            if (done < pl && mt >= 0) { mf = R.mv[i][done * 2]; mto = R.mv[i][done * 2 + 1]; }
            boolean fin = mt >= 0 && done >= pl;
            int nch = Math.max(3, (sq * 4 - 12) / 6);
            String n0 = trunc(m[0], nch), n1 = trunc(m[1], nch);
            face(g, m[0], bx + 4, top + 7, 8);
            g.text(font, n0, bx + 10, (int) top + 3, fin ? (m[0].equals(m[2]) ? 0xFFFFD34D : 0xFF808080) : 0xFFFFFFFF, true);
            face(g, m[1], bx + sq * 8 - 4, top + 7, 8);
            g.text(font, n1, bx + sq * 8 - 10 - font.width(n1), (int) top + 3, fin ? (m[1].equals(m[2]) ? 0xFFFFD34D : 0xFF808080) : 0xFFFFFFFF, true);
            drawChessBoard(g, b, bx, by, sq, lf, lt, mf, mto, frac);
            if (fin) {
                int gold = 0xFFFFD34D;
                g.fill(bx - 1, by - 1, bx + sq * 8 + 1, by, gold); g.fill(bx - 1, by + sq * 8, bx + sq * 8 + 1, by + sq * 8 + 1, gold);
                g.fill(bx - 1, by - 1, bx, by + sq * 8 + 1, gold); g.fill(bx + sq * 8, by - 1, bx + sq * 8 + 1, by + sq * 8 + 1, gold);
            }
        }
        if (R.matches.size() > D) {
            String more = "+ " + (R.matches.size() - D) + " more games";
            g.text(font, more, (int) (cx - font.width(more) / 2f), (int) (h * 0.93f), 0xFFB0B0B0, true);
        }
    }

    static final List<String> whNames = new ArrayList<>();
    static double whFinal = 0;
    static int whTick = -1;

    static void setupWheel(List<String> names, String win) {
        whNames.clear();
        List<String> others = new ArrayList<>(names);
        others.remove(win);
        Collections.shuffle(others, RNG);
        whNames.add(win);
        for (int i = 0; i < others.size() && whNames.size() < 20; i++) whNames.add(others.get(i));
        Collections.shuffle(whNames, RNG);
        int wi = whNames.indexOf(win);
        double a = 2 * Math.PI / whNames.size();
        whFinal = -Math.PI / 2 - (wi + 0.5 + (RNG.nextDouble() - 0.5) * 0.6) * a + 2 * Math.PI * 7;
        whTick = -1;
        slotRoll = 8200;
    }

    static void drawRocket(GuiGraphicsExtractor g, float x, float y, int rgb, long t, boolean fire) {
        if (fire) for (int q = 0; q < 5; q++) {
            float fl = (float) Math.sin(t / 60.0 + q * 1.7) * 1.2f;
            dot(g, x - 16 - q * 4f, y + fl, 3.8f - q * 0.6f, argb(0.95f - q * 0.15f, q < 2 ? 0xFFE060 : 0xFF7A20));
        }
        fillf(g, x - 14, y - 9, x - 6, y - 4, 0xFF000000 | rgb);
        fillf(g, x - 14, y + 4, x - 6, y + 9, 0xFF000000 | rgb);
        rrect(g, (int) x - 14, (int) y - 6, 28, 12, 6, 0xFFE8E8F0);
        dot(g, x + 14, y, 4.5f, 0xFF000000 | rgb);
        dot(g, x + 1, y, 6.4f, 0xFF3A4A66);
        face(g, spriteName, x + 1, y, 9);
        dot(g, x + 1, y - 2, 6.4f, 0x2A9FE8FF);
    }

    static void drawDuck(GuiGraphicsExtractor g, float x, float y0, int rgb, long t) {
        float y = y0 + (float) Math.sin(t / 170.0 + x * 0.07) * 1.4f;
        ellipse(g, x, y + 6, 13f, 2.2f, argb(0.45f, 0xFFFFFF));
        ellipse(g, x, y, 9.5f, 6f, 0xFFFFD83A);
        ellipse(g, x - 1.5f, y + 0.5f, 5f, 3f, 0xFFE8B820);
        dot(g, x + 8, y - 7, 4.6f, 0xFFFFD83A);
        ellipse(g, x + 13.5f, y - 6, 3.2f, 1.7f, 0xFFFF8A1E);
        fillf(g, x + 9, y - 9, x + 11, y - 7, 0xFF000000);
        face(g, spriteName, x + 3, y - 14, 9);
    }

    static void drawCar(GuiGraphicsExtractor g, float x, float y, int rgb, long t) {
        rrect(g, (int) x - 13, (int) y - 3, 26, 9, 4, 0xFF000000 | rgb);
        rrect(g, (int) x - 6, (int) y - 10, 14, 8, 3, 0xFF000000 | rgb);
        rrect(g, (int) x - 5, (int) y - 9, 12, 7, 2, 0xFFBFE6FF);
        face(g, spriteName, x + 1, y - 6, 7);
        dot(g, x - 8, y + 6, 3.4f, 0xFF1A1A1A);
        dot(g, x + 8, y + 6, 3.4f, 0xFF1A1A1A);
        dot(g, x - 8, y + 6, 1.4f, 0xFFB0B0B0);
        dot(g, x + 8, y + 6, 1.4f, 0xFFB0B0B0);
        dot(g, x + 13, y + 1, 1.6f, 0xFFFFF0A0);
        for (int q = 0; q < 3; q++) dot(g, x - 16 - q * 5, y + 5 - q, 2.2f - q * 0.5f, argb(0.35f, 0xCCCCCC));
    }

    static void drawSnail(GuiGraphicsExtractor g, float x, float y, int rgb, long t) {
        ellipse(g, x + 2, y + 5, 14f, 3f, 0xFFB59A6A);
        dot(g, x - 3, y - 2, 7.5f, 0xFF000000 | rgb);
        dot(g, x - 3, y - 2, 4.8f, argb(0.45f, 0xFFFFFF));
        dot(g, x - 3, y - 2, 2f, 0xFF000000 | rgb);
        face(g, spriteName, x + 12, y - 2, 9);
        fillf(g, x + 10, y - 11, x + 11, y - 7, 0xFFB59A6A);
        fillf(g, x + 14, y - 11, x + 15, y - 7, 0xFFB59A6A);
        dot(g, x - 12 - (float) Math.abs(Math.sin(t / 300.0)) * 2f, y + 5, 1.6f, argb(0.5f, 0xC8E8FF));
    }

    static void drawElytra(GuiGraphicsExtractor g, float x, float y0, int rgb, long t) {
        float y = y0 + (float) Math.sin(t / 220.0 + x * 0.04) * 2f;
        float fl = (float) Math.sin(t / 120.0) * 2.5f;
        ellipse(g, x - 3, y - 6 + fl, 11f, 3.4f, 0xFF000000 | ((rgb & 0xFEFEFE) >> 1));
        ellipse(g, x - 3, y + 6 - fl, 11f, 3.4f, 0xFF000000 | ((rgb & 0xFEFEFE) >> 1));
        rrect(g, (int) x - 6, (int) y - 4, 12, 8, 3, 0xFF3A4A66);
        face(g, spriteName, x + 3, y, 9);
        for (int q = 0; q < 3; q++) dot(g, x - 16 - q * 5, y + (float) Math.sin(t / 90.0 + q) * 1.5f, 1.9f - q * 0.4f, argb(0.4f, 0xFFFFFF));
    }

    static void drawTug(GuiGraphicsExtractor g, Font font, int w, int h, long t, float k) {
        int m = cfMatches.size();
        float cx = w / 2f, cy = h * 0.5f;
        bigText(g, font, "TUG OF WAR", cx, h * 0.07f, fit(font, "TUG OF WAR", 3f, w * 0.8f), 0xFFFFA24D);
        if (m == 0) return;
        int idx = 0;
        for (int i = 0; i < m; i++) if (t >= cfStart[i]) idx = i;
        String[] mt = cfMatches.get(idx);
        long lt = Math.max(0, t - cfStart[idx]);
        float p = clamp01(lt / (float) cfDur[idx]);
        boolean bWins = mt[2].equals(mt[1]);
        float side = bWins ? 1f : -1f;
        float pos = side * (p * p * (3f - 2f * p)) * 0.9f + (float) Math.sin(p * 20.0 + idx) * 0.22f * (1f - p);
        float W = w * 0.26f;
        ellipse(g, cx, cy + 12, 30f, 5f, argb(0.7f * k, 0x4A3220));
        fillf(g, cx, cy - 26, cx + 1, cy + 12, 0xAAFFFFFF);
        fillf(g, (cx - W), cy - 2, (cx + W), cy + 1, 0xFFB08850);
        float mx = cx + pos * W;
        fillf(g, mx - 1, cy - 8, mx + 1, cy + 3, 0xFFFF3030);
        for (int sd = 0; sd < 2; sd++) {
            float dir = sd == 0 ? -1f : 1f;
            boolean win = sd == 0 ? !bWins : bWins;
            boolean decided = p > 0.9f;
            for (int q = 0; q < 2; q++) {
                float fx = cx + dir * (W * (0.55f + 0.25f * q)) + pos * W * 0.55f;
                int col = 0xFF000000 | hue((sd * 2 + q + idx * 0.37f) / 4f);
                float fall = decided && !win ? 6f : 0f;
                face(g, sd == 0 ? mt[0] : mt[1], fx - dir * 3f, cy - 17 + fall, 9);
                fillf(g, fx - 3 - (dir * 2), cy - 13 + fall, fx + 3 - (dir * 2), cy + 1, col);
                fillf(g, fx - 3, cy + 1 + fall, fx - 1, cy + 11, 0xFF2A2A3A);
                fillf(g, fx + 1, cy + 1 + fall, fx + 3, cy + 11, 0xFF2A2A3A);
                fillf(g, Math.min(fx, mx), cy - 8 + fall, Math.max(fx, mx) + 1, cy - 7 + fall, col);
            }
        }
        String a = trunc(mt[0], 12), b = trunc(mt[1], 12);
        boolean shown = p > 0.88f;
        g.text(font, a, (int) (cx - W - font.width(a) / 2f), (int) cy - 40, shown ? (bWins ? 0x66FFFFFF : 0xFFFFD34D) : 0xFFFFFFFF, true);
        g.text(font, b, (int) (cx + W - font.width(b) / 2f), (int) cy - 40, shown ? (bWins ? 0xFFFFD34D : 0x66FFFFFF) : 0xFFFFFFFF, true);
        int done = 0;
        for (int i = 0; i < m; i++) if (t >= cfStart[i] + cfDur[i]) done++;
        int remaining = slotNames.size() - done;
        String info = (idx == m - 1 ? "FINAL" : "Round " + mt[3]) + "  -  " + remaining + " left";
        g.text(font, info, (int) (cx - font.width(info) / 2f), (int) (cy + 40), 0xFFFFFFFF, true);
    }

    static void drawWheel(GuiGraphicsExtractor g, Font font, int w, int h, long t, float k) {
        int n = Math.max(1, whNames.size());
        float cx = w / 2f, cy = h * 0.56f, R = Math.min(w, h) * 0.32f;
        bigText(g, font, "FORTUNE WHEEL", cx, h * 0.05f, fit(font, "FORTUNE WHEEL", 3f, w * 0.8f), 0xFFFFD34D);
        double a = 2 * Math.PI / n;
        float sp = clamp01((t - 400) / (float) (slotRoll - 900 - 400));
        float e = 1f - (float) Math.pow(1f - sp, 3);
        double th = whFinal * e;
        dot(g, cx, cy, R + 7f, argb(k, 0xB8860B));
        dot(g, cx, cy, R + 4f, argb(k, 0xFFD34D));
        var pm = g.pose();
        int steps = (int) Math.ceil(2 * Math.PI * R / 1.5);
        for (int s2 = 0; s2 < steps; s2++) {
            int seg = Math.min(n - 1, (int) ((long) s2 * n / steps));
            int col = 0xFF000000 | hue(seg / (float) n);
            if ((seg & 1) == 1) col = 0xFF000000 | ((col & 0xFEFEFE) >> 1) + 0x404040;
            pm.pushMatrix();
            pm.translate(cx, cy);
            pm.rotate((float) (th + s2 * 2 * Math.PI / steps));
            fillf(g, (R * 0.12f), -1, R, 1, col);
            pm.popMatrix();
        }
        for (int i = 0; i < n; i++) {
            pm.pushMatrix();
            pm.translate(cx, cy);
            pm.rotate((float) (th + i * a));
            fillf(g, (R * 0.12f), 0, R, 1, 0x88FFFFFF);
            pm.popMatrix();
            pm.pushMatrix();
            pm.translate(cx, cy);
            pm.rotate((float) (th + (i + 0.5) * a));
            face(g, whNames.get(i), R * 0.3f + 4f, 0f, 8);
            g.text(font, trunc(whNames.get(i), 8), (int) (R * 0.3f) + 11, -4, 0xFFFFFFFF, true);
            pm.popMatrix();
        }
        dot(g, cx, cy, R * 0.14f, 0xFFFFD34D);
        dot(g, cx, cy, R * 0.07f, 0xFF222222);
        for (int r = 0; r < 12; r++) fillf(g, (cx - (11 - r) * 0.9f), (cy - R - 14 + r), (cx + (11 - r) * 0.9f) + 1, (cy - R - 13 + r), 0xFFFF4040);
        double rel = (-Math.PI / 2 - th) / a;
        int under = Math.floorMod((int) Math.floor(rel), n);
        if (under != whTick) {
            whTick = under;
            if (sp > 0.05f && sp < 0.99f) play(SimpleSoundInstance.forUI(SoundEvents.EXPERIENCE_ORB_PICKUP, 1.5f));
        }
    }

    static void drawElim(GuiGraphicsExtractor g, Font font, int w, int h, long t, float k, int kind) {
        int n = slotNames.size(), nv = brVictims.size();
        float cx0 = w / 2f;
        String[] titles = {"BALLOON POP", "METEOR RAIN", "TNT BLAST", "CREEPER BLAST", "LAVA FLOOR"};
        int[] tcol = {0xFFFF7AC8, 0xFFFFA24D, 0xFFFF5555, 0xFF6BE06B, 0xFFFF7A2A};
        bigText(g, font, titles[kind], cx0, h * 0.05f, fit(font, titles[kind], 3f, w * 0.8f), tcol[kind]);
        int dead = 0;
        for (int i = 0; i < nv; i++) if (t >= brTime[i]) dead++;
        bigText(g, font, "Left: " + (n - dead), cx0, h * 0.12f, 1.8f, 0xFFFFFFFF);
        int maxT = 40;
        int stride = Math.max(1, (int) Math.ceil(nv / (double) (maxT - 1)));
        List<Integer> disp = new ArrayList<>();
        for (int i = 0; i < nv; i += stride) disp.add(i);
        disp.add(Math.floorMod(slotWinner.hashCode(), disp.size() + 1), -1);
        int m = disp.size();
        int cols = (int) Math.ceil(Math.sqrt(m * 1.8)), rows = (int) Math.ceil(m / (double) cols);
        float ax0 = w * 0.1f, ax1 = w * 0.9f, ay0 = h * 0.2f, ay1 = h * 0.78f;
        float cw = (ax1 - ax0) / cols, ch = (ay1 - ay0) / rows;
        int fs = Math.max(6, (int) Math.min(Math.min(cw * 0.5f, ch * 0.5f), 16f));
        for (int j = 0; j < m; j++) {
            int vi = disp.get(j);
            String nm = vi < 0 ? slotWinner : brVictims.get(vi);
            long dt = vi < 0 ? Long.MAX_VALUE : brTime[vi];
            float x = ax0 + cw * (j % cols + 0.5f), y = ay0 + ch * (j / cols + 0.5f);
            int rgb = hue(j / (float) m);
            String sn = trunc(nm, Math.max(5, (int) (cw / 6f)));
            long age = t - dt;
            if (kind == 0) {
                if (t < dt) {
                    float bob = (float) Math.sin(t / 400.0 + j) * 2f;
                    float ry = Math.min(ch * 0.38f, 17f), rx = ry * 0.85f;
                    g.fill((int) x, (int) (y + bob + ry - 2), (int) x + 1, (int) (y + bob + ry + 6), 0x99FFFFFF);
                    ellipse(g, x, y + bob - 2, rx, ry, argb(k, rgb));
                    face(g, nm, x, y + bob - 3, Math.max(6, (int) (rx * 1.1f)));
                    dot(g, x - rx * 0.5f, y + bob - ry * 0.6f, Math.max(1f, rx * 0.2f), argb(0.5f * k, 0xFFFFFF));
                    g.text(font, sn, (int) (x - font.width(sn) / 2f), (int) (y + bob + ry + 7), 0xFFFFFFFF, true);
                } else if (age < 800) {
                    burst(g, x, y, age, 2000 + j, 42f, 14, 0);
                    float al = clamp01(1f - age / 450f);
                    if (al > 0.05f) g.text(font, "POP!", (int) (x - font.width("POP!") / 2f), (int) y - 4, argb(al, 0xFFFFFF), true);
                }
            } else if (kind == 1 || kind == 4) {
                int cardW = (int) (cw * 0.86f), cardH = (int) (ch * 0.7f);
                if (t < dt) {
                    float heat = kind == 4 ? clamp01((t - (dt - 1600)) / 1600f) : 0f;
                    int base = kind == 4 ? 0xFF000000 | (((int) (0x30 + 0xB0 * heat) << 16) | ((int) (0x28 + 0x30 * heat) << 8) | 0x30) : argb(0.75f * k, 0x203050);
                    rrect(g, (int) (x - cardW / 2f), (int) (y - cardH / 2f), cardW, cardH, 5, base);
                    if (m <= 16 && ch >= 34) {
                        float ws = Math.min(1.3f, ch * 0.55f / 32f);
                        drawWalker(g, nm, x, y + ch * 0.2f, ws, t / 150.0 + j, 0.0, k);
                        g.text(font, sn, (int) (x - font.width(sn) / 2f), (int) (y + ch * 0.2f + 2), 0xFFFFFFFF, true);
                    } else {
                        face(g, nm, x, y - 3, fs);
                        g.text(font, sn, (int) (x - font.width(sn) / 2f), (int) (y + fs / 2f), 0xFFFFFFFF, true);
                    }
                    if (kind == 1 && t > dt - 450) {
                        float q = clamp01((t - (dt - 450)) / 450f);
                        float mx = x + 90f * (1f - q), my = y - 140f * (1f - q);
                        for (int i = 6; i >= 1; i--) dot(g, mx + i * 7f, my - i * 11f, 5.5f - i * 0.7f, argb(0.6f - i * 0.08f, 0xFF8A30));
                        dot(g, mx, my, 6f, 0xFFFFA030);
                        dot(g, mx, my, 3.4f, 0xFFFFE080);
                    }
                } else {
                    if (kind == 4) {
                        dot(g, x, y, Math.min(cw, ch) * 0.45f, argb(k * clamp01(1f - age / 2500f), 0xFF6A10));
                    } else ellipse(g, x, y + 2, cw * 0.3f, ch * 0.14f, argb(0.6f * k, 0x000000));
                    if (age < 900) {
                        burst(g, x, y, age, 2000 + j, 58f, 18, 1);
                        float al = clamp01(1f - age / 500f);
                        dot(g, x, y, 6f + age / 900f * cw * 0.5f, argb(al * 0.8f, 0xFF9020));
                    }
                }
            } else {
                int bw = (int) Math.min(cw * 0.6f, 28f), bh = (int) Math.min(ch * 0.5f, 22f);
                int body = kind == 2 ? 0xFFC42B2B : 0xFF3FA040;
                if (t < dt) {
                    float sx = t > dt - 900 ? (float) Math.sin(t / 25.0) * 1.2f : 0f;
                    float swell = kind == 3 && t > dt - 900 ? (t - (dt - 900)) / 900f * 3f : 0f;
                    rrect(g, (int) (x - bw / 2f + sx - swell), (int) (y - bh / 2f - swell), bw + (int) (2 * swell), bh + (int) (2 * swell), 3, body);
                    if (kind == 2) g.fill((int) (x - bw / 2f + sx), (int) y - 2, (int) (x + bw / 2f + sx), (int) y + 2, 0xFFF4F4F4);
                    else { g.fill((int) (x - 4 + sx), (int) y - 1, (int) (x - 1 + sx), (int) y + 2, 0xFF103010); g.fill((int) (x + 1 + sx), (int) y - 1, (int) (x + 4 + sx), (int) y + 2, 0xFF103010); }
                    face(g, nm, x + sx, y - bh / 2f - fs / 2f - 1f, fs);
                    if (t > dt - 900 && ((t - (dt - 900)) / 90) % 2 == 0) rrect(g, (int) (x - bw / 2f + sx), (int) (y - bh / 2f), bw, bh, 3, 0x99FFFFFF);
                    g.text(font, sn, (int) (x - font.width(sn) / 2f), (int) (y + bh / 2f + 2), 0xFFFFFFFF, true);
                } else {
                    ellipse(g, x, y + 3, cw * 0.28f, ch * 0.13f, argb(0.6f * k, 0x000000));
                    if (age < 900) {
                        float pr = age / 900f;
                        dot(g, x, y, 6f + pr * cw * 0.9f, argb((1f - pr) * 0.9f, kind == 2 ? 0xFF9020 : 0x7AFF7A));
                        ring(g, x, y, 8f + pr * cw * 1.2f, 0xFFE060, 1f - pr);
                        burst(g, x, y, age, 2000 + j, 70f, 22, 1);
                    }
                }
            }
        }
        int shownEv = 0;
        for (int i = nv - 1; i >= 0 && shownEv < 4; i--) {
            if (t < brTime[i]) continue;
            float al = clamp01(1f - (t - brTime[i] - 2500) / 800f);
            if (al > 0.05f) {
                String ev = kind == 0 ? brKillers.get(i) + " popped " + brVictims.get(i) : kind == 1 ? "A meteor hit " + brVictims.get(i) : kind == 2 ? brVictims.get(i) + " blew up" : kind == 3 ? "A creeper got " + brVictims.get(i) : brVictims.get(i) + " fell into the lava";
                g.text(font, ev, (int) ax0, (int) (ay1 + 12 + shownEv * 10), argb(al, 0xFFFFFF), true);
            }
            shownEv++;
        }
    }

    /** A full-body skin that walks (legs and arms swing, body bobs). tilt rotates it around its feet (falling over). */
    static void drawWalker(GuiGraphicsExtractor g, String name, float cx, float feetY, float S, double ph, double tilt, float alpha) {
        List<Part> ps = dancerParts(name);
        if (ps == null || ps.size() < 6 || alpha <= 0.02f) return;
        double sw = Math.sin(ph) * 0.6;
        double[] ang = {sw, -sw, 0.0, -sw * 0.9, sw * 0.9, 0.0};
        int[][] piv = {{-2, 20}, {2, 20}, {0, 20}, {-6, 9}, {6, 9}, {0, 8}};
        float bob = (float) Math.abs(Math.sin(ph)) * 0.9f * S;
        int al = (int) (Math.min(1f, alpha) * 255) << 24;
        var m = g.pose();
        m.pushMatrix();
        m.translate(0f, -bob);
        if (tilt != 0.0) { m.translate(cx, feetY); m.rotate((float) tilt); m.translate(-cx, -feetY); }
        for (int pi = 0; pi < 6; pi++) {
            Part p = ps.get(pi);
            float px = cx + piv[pi][0] * S, py = feetY + (piv[pi][1] - 32) * S;
            m.pushMatrix();
            m.translate(px, py);
            m.rotate((float) ang[pi]);
            m.translate(-px, -py);
            for (int j = 0; j < p.h; j++) for (int i = 0; i < p.w; i++) {
                int c = p.front[j][i];
                if ((c >>> 24) < 128) continue;
                int x1 = Math.round(cx + (p.ox + i) * S), x2 = Math.round(cx + (p.ox + i + 1) * S);
                int y1 = Math.round(feetY + (p.oy + j - 32) * S), y2 = Math.round(feetY + (p.oy + j + 1 - 32) * S);
                g.fill(x1, y1, Math.max(x2, x1 + 1), Math.max(y2, y1 + 1), (c & 0xFFFFFF) | al);
            }
            m.popMatrix();
        }
        m.popMatrix();
    }

    static void drawRoyale(GuiGraphicsExtractor g, Font font, int w, int h, long t, float k) {
        int n = slotNames.size(), nv = brVictims.size();
        float cx0 = w / 2f;
        bigText(g, font, "BATTLE ROYALE", cx0, h * 0.05f, fit(font, "BATTLE ROYALE", 3f, w * 0.8f), 0xFFFF7A7A);
        float ax0 = w * 0.1f, ax1 = w * 0.9f, ay0 = h * 0.24f, ay1 = h * 0.74f;
        rrect(g, (int) ax0 - 8, (int) ay0 - 30, (int) (ax1 - ax0) + 16, (int) (ay1 - ay0) + 40, 14, argb(0.4f * k, 0x101828));
        int alive = n;
        for (int i = 0; i < nv; i++) if (t >= brTime[i]) alive--;
        long lastDeath = nv == 0 ? 0 : brTime[nv - 1];
        float q = nv == 0 ? 1f : clamp01((t - lastDeath - 400) / 700f);
        q = q * q * (3f - 2f * q);
        float u = t / 1000f;
        int stride = Math.max(1, (int) Math.ceil(nv / 35.0));
        List<String> disp = new ArrayList<>();
        for (int i = 0; i < nv; i += stride) disp.add(brVictims.get(i));
        disp.add(Math.floorMod(slotWinner.hashCode(), disp.size() + 1), slotWinner);
        int dn = disp.size();
        float S = Math.max(0.7f, Math.min(1.2f, h / 260f));
        for (int j = 0; j < dn; j++) {
            String nm = disp.get(j);
            Integer vi = brIndex.get(nm);
            long dt = vi == null ? Long.MAX_VALUE : brTime[vi];
            float fx = (ax0 + ax1) / 2f + (float) (Math.sin(u * (0.5f + 0.6f * rnd(j, 1)) + rnd(j, 2) * 6.28f) * 0.42f + Math.sin(u * 1.7f + rnd(j, 3) * 6.28f) * 0.08f) * (ax1 - ax0);
            float fy = (ay0 + ay1) / 2f + (float) (Math.cos(u * (0.45f + 0.6f * rnd(j, 4)) + rnd(j, 5) * 6.28f) * 0.42f + Math.cos(u * 1.9f + rnd(j, 6) * 6.28f) * 0.08f) * (ay1 - ay0);
            double ph = t / 140.0 + rnd(j, 7) * 6.28;
            if (t < dt) {
                float px2 = fx, py2 = fy, sc = S;
                if (vi == null) { px2 = fx + ((ax0 + ax1) / 2f - fx) * q; py2 = fy + (((ay0 + ay1) / 2f) - fy) * q; sc = S * (1f + 0.5f * q); }
                ellipse(g, px2, py2 + 1, 9f * sc, 2.2f * sc, argb(0.3f * k, 0x000000));
                drawWalker(g, nm, px2, py2, sc, ph, 0.0, k);
                if (dn <= 18 || vi == null && q > 0.5f) {
                    String tn = trunc(nm, 12);
                    g.text(font, tn, (int) (px2 - font.width(tn) / 2f), (int) (py2 - 32 * sc - 10), 0xFFFFFFFF, true);
                }
            } else if (t - dt < 900) {
                long age = t - dt;
                float tilt = Math.min(1f, age / 260f) * 1.5708f * (rnd(j, 8) > 0.5f ? 1f : -1f);
                drawWalker(g, nm, fx, fy, S, ph, tilt, 1f - age / 900f);
                burst(g, fx, fy - 12f * S, age, 1000 + (vi == null ? 0 : vi), 55f, 16, 1);
            }
        }
        bigText(g, font, "Alive: " + alive, cx0, h * 0.12f, 1.8f, 0xFFFFFFFF);
        int shownEv = 0;
        for (int i = nv - 1; i >= 0 && shownEv < 4; i--) {
            if (t < brTime[i]) continue;
            float al = clamp01(1f - (t - brTime[i] - 2500) / 800f);
            if (al > 0.05f) {
                String ev = brKillers.get(i) + " eliminated " + brVictims.get(i);
                g.text(font, ev, (int) ax0 - 4, (int) (ay1 + 16 + shownEv * 10), argb(al, 0xFFFFFF), true);
            }
            shownEv++;
        }
    }

    static void drawSlotMachine(GuiGraphicsExtractor g, Font font, int w, int h, long t) {
        float in = clamp01(t / 600f), out = t > slotTotal - 600 ? clamp01((slotTotal - t) / 600f) : 1f;
        float k = Math.min(in, out);
        float slide = easeOutBack(in) * (out * out * (3f - 2f * out));
        g.fill(0, 0, w, h, argb(0.6f * k, 0x000000));
        final float mw = Math.min(w * 0.88f, 340f), mh = 150f;
        float cx = w / 2f;
        float baseY = Math.max(6f, h * 0.5f - 125f);
        int y0 = (int) (baseY - (1f - slide) * (baseY + mh + 20f));
        int x0 = (int) (cx - mw / 2f), x1 = (int) (cx + mw / 2f), yb = y0 + (int) mh;

        // machine body
        rrect(g, x0 - 4, y0 - 4, x1 - x0 + 8, yb - y0 + 8, 12, 0xFFFFC93C);
        rrect(g, x0, y0, x1 - x0, yb - y0, 9, 0xFF8E1616);
        rrect(g, x0 + 4, y0 + 4, x1 - x0 - 8, yb - y0 - 8, 7, 0xFF6F0F0F);
        for (int i = x0, n = 0; i < x1; i += 14, n++) {
            int col = ((n + (int) (t / 160)) & 1) == 0 ? 0xFFFFF2A0 : 0xFF8A6A10;
            dot(g, i + 2, y0 - 1, 2.6f, col);
            dot(g, i + 2, yb + 1, 2.6f, col);
        }
        bigText(g, font, "* GIVEAWAY *", cx, y0 + 8, fit(font, "* GIVEAWAY *", 2f, mw - 20f), 0xFFFFD34D);
        String pz = "Prize: " + trunc(slotPrize, 34);
        g.text(font, pz, (int) (cx - font.width(pz) / 2f), y0 + 28, 0xFFFFFFFF, true);

        // reel window
        final int wx0 = x0 + 16, wx1 = x1 - 46, wy0 = y0 + 44, rowH = 30, wh = 90;
        rrect(g, wx0 - 3, wy0 - 3, wx1 - wx0 + 6, wh + 6, 8, 0xFFB8860B);
        rrect(g, wx0 - 1, wy0 - 1, wx1 - wx0 + 2, wh + 2, 7, 0xFFFFD34D);
        rrect(g, wx0, wy0, wx1 - wx0, wh, 6, 0xFF0A0A12);
        g.fill(wx0, wy0 + 30, wx1, wy0 + 60, argb(0.16f, 0xFFD34D));
        int n = Math.max(1, slotNames.size());
        float target = n * Math.max(3, 24 / n + 1) + slotWinIdx;
        float p = clamp01(t / (float) slotRoll);
        float eased = 1f - (float) Math.pow(1f - p, 4);
        float pos = target * eased;
        int base = (int) Math.floor(pos);
        if (base != slotLastIdx && t < slotRoll + 200) {
            slotLastIdx = base;
            play(SimpleSoundInstance.forUI(SoundEvents.EXPERIENCE_ORB_PICKUP, 1.4f + 0.3f * p));
        }
        for (int d = -2; d <= 2; d++) {
            int idx = base + d;
            float cy = wy0 + wh / 2f + (idx - pos) * rowH;
            float al = 1f - Math.min(1f, Math.abs(cy - (wy0 + wh / 2f)) / (1.55f * rowH));
            if (al < 0.06f || slotNames.isEmpty()) continue;
            String nm = slotNames.get(Math.floorMod(idx, n));
            float sc = fit(font, nm, 2f, (wx1 - wx0) - 14f);
            boolean win = t >= slotRoll && d == 0 && idx == base;
            int col = win ? (0xFF000000 | ((((t / 120) & 1) == 0) ? 0xFFD34D : 0xFFFFFF)) : argb(al, 0xFFFFFF);
            bigText(g, font, nm, (wx0 + wx1) / 2f, cy - 4f * sc, sc, col);
        }

        // lever
        int lx = x1 - 26;
        float pull = t < 600 ? (float) Math.sin(t / 600.0 * Math.PI) : 0f;
        int ky = (int) (wy0 + 4 + pull * 40f);
        g.fill(lx, ky, lx + 4, wy0 + 64, 0xFFCCCCCC);
        disc(g, lx + 2, ky, 7f, 0xFFD02020);
        g.fill(lx - 4, wy0 + 62, lx + 8, wy0 + 72, 0xFF444444);

        // celebration
        long ct = t - slotRoll;
        if (ct >= 0) {
            if (!slotLanded) {
                slotLanded = true;
                play(SimpleSoundInstance.forUI(SoundEvents.PLAYER_LEVELUP, 1f));
            }
            if (ct < 350) g.fill(0, 0, w, h, argb(0.5f * (1f - ct / 350f), 0xFFFFFF));
            for (int j = 0; j < 8; j++) burst(g, w * (0.12f + 0.76f * rnd(j, 5)), h * (0.1f + 0.6f * rnd(j, 6)), ct - j * 350L, 700 + j, 110f, 34, j % 3 == 0 ? 1 : 0);
            for (int i = 0; i < 90; i++) {
                float x = rnd(i, 1) * w + (float) Math.sin(t / 400.0 + i) * 12f;
                float y = (t * (0.05f + 0.07f * rnd(i, 2)) + rnd(i, 4) * h * 2) % (h + 12) - 6;
                int sz = 2 + (int) (rnd(i, 8) * 3);
                dot(g, x, y, sz * 0.7f, argb(k, hue(rnd(i, 3))));
            }
            float pop = easeOutBack(clamp01(ct / 600f));
            float ty = Math.min(yb + 14f, h - 62f);
            bigText(g, font, "WINNER!", cx, ty, 2.2f * pop, 0xFFFFD34D);
            rainbowText(g, font, slotWinner, cx, ty + 24f, Math.max(0.1f, fit(font, slotWinner, 4f * pop, w * 0.9f)), t);
        }
    }

    static void ssBegin(GuiGraphicsExtractor g, int sc) { var m = g.pose(); m.pushMatrix(); m.scale(1f / sc, 1f / sc); }
    static void ssEnd(GuiGraphicsExtractor g) { g.pose().popMatrix(); }

    /** Rectangle with fractional coordinates (drawn at 3x resolution). */
    static void fillf(GuiGraphicsExtractor g, float x0, float y0, float x1, float y1, int col) {
        ssBegin(g, 3);
        int a = Math.round(x0 * 3), b = Math.round(y0 * 3), c = Math.round(x1 * 3), d = Math.round(y1 * 3);
        if (c <= a) c = a + 1;
        if (d <= b) d = b + 1;
        g.fill(a, b, c, d, col);
        ssEnd(g);
    }

    static void dot(GuiGraphicsExtractor g, float cx, float cy, float r, int col) {
        if (r <= 0.15f) return;
        int sc = r > 30f ? 1 : r > 12f ? 2 : 3;
        ssBegin(g, sc);
        float X = cx * sc, Y = cy * sc, R = r * sc;
        int x = Math.round(X), y = Math.round(Y), ri = (int) Math.ceil(R);
        for (int dy = -ri; dy < ri; dy++) {
            double yy = dy + 0.5;
            double q = R * R - yy * yy;
            if (q <= 0) continue;
            int half = (int) Math.round(Math.sqrt(q));
            if (half <= 0) continue;
            g.fill(x - half, y + dy, x + half, y + dy + 1, col);
        }
        ssEnd(g);
    }

    static void rrect(GuiGraphicsExtractor g, int x, int y, int w, int h, int r, int col) {
        if (w <= 0 || h <= 0) return;
        r = Math.max(0, Math.min(r, Math.min(w, h) / 2));
        int sc = r > 16 ? 2 : 3;
        ssBegin(g, sc);
        int X = x * sc, Y = y * sc, W = w * sc, H = h * sc, R = r * sc;
        for (int i = 0; i < R; i++) {
            double dy = R - i - 0.5;
            int inset = (int) Math.round(R - Math.sqrt(Math.max(0.0, (double) R * R - dy * dy)));
            g.fill(X + inset, Y + i, X + W - inset, Y + i + 1, col);
            g.fill(X + inset, Y + H - 1 - i, X + W - inset, Y + H - i, col);
        }
        if (H - 2 * R > 0) g.fill(X, Y + R, X + W, Y + H - R, col);
        ssEnd(g);
    }

    static void ellipse(GuiGraphicsExtractor g, float cx, float cy, float rx, float ry, int col) {
        if (rx <= 0.15f || ry <= 0.15f) return;
        int sc = Math.max(rx, ry) > 30f ? 1 : Math.max(rx, ry) > 12f ? 2 : 3;
        ssBegin(g, sc);
        float X = cx * sc, Y = cy * sc, RX = rx * sc, RY = ry * sc;
        int x = Math.round(X), y = Math.round(Y), ri = (int) Math.ceil(RY);
        for (int dy = -ri; dy < ri; dy++) {
            double yy = (dy + 0.5) / RY;
            double q = 1.0 - yy * yy;
            if (q <= 0) continue;
            int half = (int) Math.round(RX * Math.sqrt(q));
            if (half <= 0) continue;
            g.fill(x - half, y + dy, x + half, y + dy + 1, col);
        }
        ssEnd(g);
    }

    static void drawGiveawayHud(GuiGraphicsExtractor g, Font font, int w, int h, long now) {
        List<String> names = new ArrayList<>(gwEntrants);
        int show = Math.min(8, names.size());
        int bw = 150, bh = 42 + show * 12 + (twRun ? 11 : 0);
        int x = w - bw - 6, y = Math.max(40, h / 3);
        rrect(g, x - 1, y - 1, bw + 2, bh + 2, 8, 0x55FFD34D);
        rrect(g, x, y, bw, bh, 7, argb(Math.min(0.85f, hudA() * 1.25f), 0x000000));
        g.text(font, "GIVEAWAY  " + mmss(gwEnd - now), x + 8, y + 6, 0xFFFFD34D, true);
        g.text(font, trunc(gwPrize, 22), x + 8, y + 17, 0xFFFFFFFF, true);
        g.text(font, "Joined: " + names.size(), x + 8, y + 28, 0xFF9BFFB0, true);
        int yy = y + 40;
        for (String nm : names.subList(names.size() - show, names.size())) { face(g, nm, x + 13, yy + 4, 10); g.text(font, trunc(nm, 16), x + 22, yy, 0xFFE8E8E8, true); yy += 12; }
        if (twRun) g.text(font, "Twitch: !join <name>", x + 8, yy + 1, 0xFFB38CFF, true);
    }

    static float fit(Font f, String s, float want, float maxW) { return Math.min(want, maxW / Math.max(1, f.width(s))); }

    static float clamp01(float v) { return Math.max(0f, Math.min(1f, v)); }

    // level 6 (black hole) and level 7 (big bang)
    static void drawBlackHole(GuiGraphicsExtractor g, Font font, int w, int h, long t) {
        final boolean big = animTier == 6;
        float in = Math.min(1f, t / 800f), out = t > animMs - 1200 ? (animMs - t) / 1200f : 1f;
        float k = Math.max(0f, Math.min(in, out));
        float holeX = w / 2f, holeY = h * 0.62f;
        float rmax = Math.min(w, h) * 0.17f;
        float grow = clamp01(t / 2500f); grow = 1f - (1f - grow) * (1f - grow) * (1f - grow);
        float collapse = t > animMs - 1500 ? clamp01((animMs - t) / 1500f) : 1f;
        float R = rmax * grow * collapse * (1f + 0.04f * (float) Math.sin(t / 90.0));

        var m = g.pose();
        m.pushMatrix();
        float shake = (t < 3200 ? 1f + t / 1500f : (t < 5500 ? 6f : 2.5f)) * k;
        m.translate((float) Math.sin(t / 21.0) * shake, (float) Math.cos(t / 17.0) * shake);

        g.fill(-12, -12, w + 12, h + 12, argb(0.82f * k, 0x000008));

        // stars sucked into the hole
        float maxR = Math.max(w, h) * 0.75f;
        for (int i = 0; i < 150; i++) {
            float spd = 0.00006f + 0.00012f * rnd(i, 2);
            float ph = (t * spd + rnd(i, 1)) % 1f;
            float r = (1f - ph) * maxR;
            float a = rnd(i, 3) * 6.2832f + ph * 2.5f;
            float x = holeX + (float) Math.cos(a) * r, y = holeY + (float) Math.sin(a) * r * 0.7f;
            float br = Math.min(1f, ph * 3f);
            dot(g, x, y, 1.2f, argb(k * br, 0xFFFFFF));
            float r2 = (1f - ph + 0.015f) * maxR, a2 = a - 0.04f;
            g.fill((int) (holeX + Math.cos(a2) * r2), (int) (holeY + Math.sin(a2) * r2 * 0.7f), (int) (holeX + Math.cos(a2) * r2) + 1, (int) (holeY + Math.sin(a2) * r2 * 0.7f) + 1, argb(k * br * 0.5f, 0xAAC8FF));
        }

        // accretion disc: back half, hole, front half
        for (int pass = 0; pass < 2; pass++) {
            if (pass == 1) {
                disc(g, holeX, holeY, R * 1.4f, argb(0.12f * k, big ? 0xFFFFFF : 0xA040FF));
                disc(g, holeX, holeY, R * 1.2f, argb(0.22f * k, 0xFF9A30));
                disc(g, holeX, holeY, R * 1.06f, argb(0.45f * k, 0xFFFFFF));
                disc(g, holeX, holeY, R, argb(k, 0x000000));
            }
            if (R > 2f) for (int i = 0; i < 240; i++) {
                float rr = R * (1.25f + 2.4f * rnd(i, 11));
                float sp = 2.4f / (rr / R);
                float a = rnd(i, 12) * 6.2832f + t / 1000f * sp * 2f;
                boolean front = Math.sin(a) >= 0;
                if (front != (pass == 1)) continue;
                float x = holeX + (float) Math.cos(a) * rr, y = holeY + (float) Math.sin(a) * rr * 0.32f;
                float hot = 1f - (rr / R - 1.25f) / 2.4f;
                int rgb = big ? hue(a / 6.2832f + t / 1500f) : hot > 0.6f ? 0xFFE6A0 : hot > 0.3f ? 0xFF8A1F : 0xB040FF;
                dot(g, x, y, 1.5f, argb(k, rgb));
            }
        }

        // flash when the figure shoots out
        float em = clamp01((t - 3200) / 2300f);
        em = 1f - (1f - em) * (1f - em);
        final float S = big ? 3.2f : 3.0f;
        final float cx = holeX;
        final float baseY = 39 * S + 62;
        if (em > 0.04f) {
            final float es = S * em;
            final float feetY = holeY + (baseY - holeY) * em - (em < 1f ? (float) Math.sin(em * Math.PI) * 25f : 0f);
            final double ang = Math.sin(t / 500.0) * 0.4;
            double wv = t / 150.0;
            drawFigure(g, cx, feetY, ang, es, Math.sin(wv) * 0.2, Math.sin(wv + 0.9) * 0.8, () -> drawSign(g, font, cx, feetY, ang, es));
        }

        // effects once the figure is out
        if (t > 4800) {
            if (animTier >= 5) {
                for (int q = 0; q < 4; q++) {
                    float p = ((t - 4800 + q * 600) % 2400) / 2400f;
                    ring(g, holeX, holeY, p * Math.max(w, h) * 0.7f, big ? hue(q * 0.25f + t / 800f) : 0xFFD700, (1f - p) * 0.7f * k);
                }
                int n = big ? 150 : 90;
                for (int i = 0; i < n; i++) {
                    float x = rnd(i, 7) * w;
                    float y = (t * (0.18f + 0.2f * rnd(i, 8)) + rnd(i, 9) * h * 2) % (h + 20) - 10;
                    dot(g, x, y, 3.2f, argb(k, 0xB8860B));
                dot(g, x, y, 2.4f, argb(k, (i & 1) == 0 ? 0xFFD700 : 0xFFF2A0));
                }
            }
            bursts(g, w, h, t, 5000, big ? 150 : 260, big ? 170f : 140f, 40, 500, 1);
            if (big) bursts(g, w, h, t, 5100, 230, 130f, 30, 1500, 1);
        }

        // the name, HUGE
        String name = animName == null ? "" : animName;
        if (t > 4300) {
            float pop = clamp01((t - 4300) / 700f);
            float sc = fit(font, name, 7f, w * 0.92f) * (0.4f + 0.6f * pop) * (1f + 0.05f * (float) Math.sin(t / 110.0));
            float ny = holeY + rmax + 8f;
            rainbowText(g, font, name, w / 2f, Math.min(ny, h - 9f * sc - 26f), sc, t);
            float ay = Math.min(ny + 9f * sc + 4f, h - 20f);
            bigText(g, font, fmt(animAmount), w / 2f, ay, 2.2f, 0xFF000000 | 0xFFD700);
        }
        String title = big ? "BIG BANG!!!" : "BLACK HOLE PAYMENT!";
        rainbowText(g, font, title, w / 2f, 8f, fit(font, title, 3f, w * 0.92f), t);
        m.popMatrix();

        // flashes
        if (t > 3100 && t < 3700) g.fill(0, 0, w, h, argb((big ? 1f : 0.8f) * (1f - Math.abs(t - 3300) / 400f), 0xFFFFFF));
        if (big && t > 4800) { long ph = t % 700; if (ph < 120 && t < animMs - 900) g.fill(0, 0, w, h, argb(0.4f * (1f - ph / 120f), 0xFFFFFF)); }
    }

    static void drawAnimation(GuiGraphicsExtractor g, Font font, int w, int h, long t) {
        final int tier = animTier;
        float in = Math.min(1f, t / 500f), out = t > animMs - 500 ? (animMs - t) / 500f : 1f;
        float k = Math.min(in, out);
        float ease = easeOutBack(in) * (out * out * (3f - 2f * out));

        // sounds for the bigger levels
        if (tier >= 2 && t >= animSoundNext) {
            long iv = tier == 2 ? 700 : tier == 3 ? 380 : tier == 4 ? 230 : 260;
            float pitch = 0.6f + rnd((int) (t / 50), 3) * 1.2f;
            var sm = Minecraft.getInstance().getSoundManager();
            play(SimpleSoundInstance.forUI(tier == 4 && (t / iv) % 6 == 0 ? SoundEvents.PLAYER_LEVELUP : SoundEvents.EXPERIENCE_ORB_PICKUP, pitch));
            animSoundNext = t + iv;
        }
        if (tier >= 5) { drawBlackHole(g, font, w, h, t); return; }

        final float S = tier == 0 ? 1.9f : tier == 1 ? 2.1f : tier == 2 ? 2.4f : tier == 3 ? 2.9f : 3.1f;
        final float cx = w / 2f;
        final float baseY = 39 * S + 62;
        float jump = tier >= 3 ? (float) Math.abs(Math.sin(t / 180.0)) * (tier == 4 ? 16f : 10f) : 0f;
        final float feetY = baseY - (1 - ease) * (baseY + 80f) - jump * ease;

        var m = g.pose();
        m.pushMatrix();
        float shake = tier == 3 ? 2.5f : tier == 4 ? 6f : 0f;
        if (shake > 0) m.translate((float) Math.sin(t / 23.0) * shake * k, (float) Math.cos(t / 19.0) * shake * k);

        // dark backdrop for the big levels, light rays for level 3+
        if (tier >= 3) g.fill(-10, -10, w + 10, h + 10, argb(0.28f * k, tier == 4 ? 0x200010 : 0x000020));
        if (tier >= 2) {
            for (int i = 0; i < 9; i++) {
                float rx = cx + (i - 4) * w / 9f + (float) Math.sin(t / 700.0 + i) * 20f;
                g.fill((int) rx, 0, (int) rx + 6 + tier * 2, h, argb((0.05f + 0.02f * tier) * k, hue(t / 2500f + i * 0.11f)));
            }
        }
        // snow
        for (int i = 0; i < 40; i++) {
            float sx = ((i * 97) % Math.max(1, w)) + (float) Math.sin(t / 500.0 + i) * 8;
            float sy = ((t / 14f) + i * 53) % Math.max(1, h);
            dot(g, sx, sy, 1.7f, argb(0.6f * k, 0xFFFFFF));
        }
        // confetti
        if (tier >= 1) {
            int n = tier == 1 ? 40 : tier == 2 ? 70 : tier == 3 ? 110 : 170;
            for (int i = 0; i < n; i++) {
                float x = rnd(i, 1) * w + (float) Math.sin(t / 400.0 + i) * 12f;
                float y = (t * (0.05f + 0.07f * rnd(i, 2)) + rnd(i, 4) * h * 2) % (h + 12) - 6;
                int sz = 2 + (int) (rnd(i, 8) * 3);
                dot(g, x, y, sz * 0.7f, argb(k, hue(rnd(i, 3))));
            }
        }
        // gold rain
        if (tier >= 3) {
            int n = tier == 3 ? 70 : 160;
            for (int i = 0; i < n; i++) {
                float x = rnd(i, 7) * w;
                float y = (t * (0.18f + 0.2f * rnd(i, 8)) + rnd(i, 9) * h * 2) % (h + 20) - 10;
                dot(g, x, y, 3.2f, argb(k, 0xB8860B));
                dot(g, x, y, 2.4f, argb(k, (i & 1) == 0 ? 0xFFD700 : 0xFFF2A0));
            }
        }

        final double ang = tier >= 3 ? Math.sin(t / 400.0) * 0.5 : Math.sin(t / 900.0) * 0.3;
        double wv = t / (tier >= 3 ? 150.0 : 260.0);
        double phi1 = Math.sin(wv) * (tier >= 3 ? 0.25 : 0.12);
        double phi2 = Math.sin(wv + 0.9) * (tier >= 3 ? 0.8 : 0.5);
        if (tier >= 1) {                                       // soft glow behind the figure
            dot(g, cx, feetY - 16f * S, 40f * S, argb(0.07f * k, hue(t / 2000f)));
            dot(g, cx, feetY - 16f * S, 27f * S, argb(0.09f * k, 0xFFE9A0));
        }
        drawFigure(g, cx, feetY, ang, S, phi1, phi2, () -> drawSign(g, font, cx, feetY, ang, S));

        // shockwave rings
        if (tier >= 3) {
            for (int q = 0; q < (tier == 3 ? 3 : 5); q++) {
                float p = ((t + q * 480) % 1500) / 1500f;
                ring(g, cx, feetY - 60f, p * Math.max(w, h) * 0.65f, tier == 4 ? hue(q * 0.2f + t / 900f) : 0xFFD700, (1f - p) * 0.7f * k);
            }
        }
        // fireworks / explosions
        if (tier == 2) bursts(g, w, h, t, 300, 650, 80f, 26, 100, 0);
        if (tier == 3) bursts(g, w, h, t, 250, 360, 115f, 36, 200, 1);
        if (tier == 4) {
            bursts(g, w, h, t, 200, 170, 165f, 44, 300, 1);
            bursts(g, w, h, t, 330, 260, 125f, 30, 900, 1);
        }

        // banner
        final float pop = Math.max(0.05f, easeOutBack(clamp01((t - 300) / 500f)));
        String banner = tier == 1 ? "PAYMENT!" : tier == 2 ? "BIG PAYMENT!" : tier == 3 ? "INSANE PAYMENT!!!" : "BILLIONAIRE!!!";
        float by = feetY + 12f;
        if (tier == 1) bigText(g, font, banner, cx, by, 2f * pop, 0xFFFFFFFF);
        else if (tier == 2) bigText(g, font, banner, cx, by, 2.5f * pop, 0xFF000000 | hue(t / 700f));
        else if (tier == 3) rainbowText(g, font, banner, cx, by, fit(font, banner, 3f * pop, w * 0.92f), t);
        else {
            float pulse = 3.4f + (float) Math.sin(t / 100.0) * 0.5f;
            rainbowText(g, font, banner, cx, by, fit(font, banner, pulse * pop, w * 0.92f), t);
        }
        if (tier >= 1) {
            float asc = tier == 1 ? 2f : tier == 2 ? 2.5f : tier == 3 ? 3f : 3.6f;
            bigText(g, font, fmt(animAmount), cx, by + 11f * asc + 6f, (2f + tier * 0.3f) * pop, 0xFF000000 | 0xFFD700);
        }
        m.popMatrix();

        // screen flashes (not shaken)
        if (tier >= 3) {
            long iv = tier == 3 ? 1100 : 480;
            long ph = t % iv;
            if (ph < 140 && t < animMs - 700) g.fill(0, 0, w, h, argb((tier == 3 ? 0.30f : 0.55f) * (1f - ph / 140f), 0xFFFFFF));
        }
        if (tier == 4 && t < 500) g.fill(0, 0, w, h, argb(0.9f * (1f - t / 500f), 0xFFE9A0));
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
        if (v >= 1_000_000_000_000L) return String.format(Locale.US, "$%.2fT", v / 1e12);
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
            if (o.has("ptoday")) profitToday = o.get("ptoday").getAsLong();
            if (o.has("date")) baselineDate = o.get("date").getAsString();
            // older versions stored 100M as default; only trust the stored value from config version 2 on
            if (o.has("v") && o.get("v").getAsInt() >= CONFIG_VERSION && o.has("min")) tierMin[0] = Math.max(1L, o.get("min").getAsLong());
            if (o.has("tiers")) { JsonArray ta = o.getAsJsonArray("tiers"); for (int i = 0; i < tierMin.length && i < ta.size(); i++) tierMin[i] = Math.max(1L, ta.get(i).getAsLong()); }
            if (o.has("animOn")) animOn = o.get("animOn").getAsBoolean();
            if (o.has("soundOn")) soundOn = o.get("soundOn").getAsBoolean();
            if (o.has("goal")) goalAmt = o.get("goal").getAsLong();
            if (o.has("gwMin")) gwMinutes = Math.max(1, o.get("gwMin").getAsInt());
            if (o.has("gwAuto")) gwAuto = o.get("gwAuto").getAsBoolean();
            if (o.has("menuTheme")) menuTheme = Math.max(0, Math.min(MENU_THEMES.length - 1, o.get("menuTheme").getAsInt()));
            if (o.has("ha")) hudAlpha = Math.max(0, Math.min(HUD_ALPHA.length - 1, o.get("ha").getAsInt()));
            if (o.has("pmax")) payMax = Math.max(0L, o.get("pmax").getAsLong());
            if (o.has("rs")) realSkin = o.get("rs").getAsBoolean();
            if (o.has("menuAlpha")) menuAlpha = Math.max(0, Math.min(MENU_ALPHA.length - 1, o.get("menuAlpha").getAsInt()));
            if (o.has("gwMode")) gwMode = Math.max(0, Math.min(GW_MODES.length - 1, o.get("gwMode").getAsInt()));
            if (o.has("twChannel")) twChannel = o.get("twChannel").getAsString();
            if (o.has("twOn")) twOn = o.get("twOn").getAsBoolean();
            normTiers(0);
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
            o.addProperty("ptoday", profitToday); o.addProperty("baseline", baseline); o.addProperty("date", baselineDate); o.addProperty("min", tierMin[0]);
            JsonArray ta = new JsonArray(); for (long v : tierMin) ta.add(v); o.add("tiers", ta); o.addProperty("menuTheme", menuTheme);
            o.addProperty("gwMin", gwMinutes); o.addProperty("animOn", animOn); o.addProperty("soundOn", soundOn); o.addProperty("goal", goalAmt); o.addProperty("menuAlpha", menuAlpha); o.addProperty("ha", hudAlpha); o.addProperty("rs", realSkin); o.addProperty("pmax", payMax); o.addProperty("gwMode", gwMode); o.addProperty("twChannel", twChannel); o.addProperty("twOn", twOn); o.addProperty("gwAuto", gwAuto);
            o.addProperty("streak", winstreak); o.addProperty("best", bestStreak);
            o.add("wx", ints(wx)); o.add("wy", ints(wy)); o.add("wth", ints(wth));
            o.add("ws", ints(new int[]{wshow[0] ? 1 : 0, wshow[1] ? 1 : 0, wshow[2] ? 1 : 0}));
            Files.writeString(FILE, o.toString());
        } catch (Exception ignored) {}
    }
}
