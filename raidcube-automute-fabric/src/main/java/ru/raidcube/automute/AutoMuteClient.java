package ru.raidcube.automute;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.util.ScreenshotRecorder;
import net.minecraft.text.Text;
import com.mojang.brigadier.arguments.StringArgumentType;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class AutoMuteClient implements ClientModInitializer {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final MinecraftClient CLIENT = MinecraftClient.getInstance();
    private static final Path CONFIG_PATH = CLIENT.runDirectory.toPath().resolve("config").resolve("raidcube-automute.json");
    private static final Path EVIDENCE_DIR = CLIENT.runDirectory.toPath().resolve("raidcube-automute-evidence");
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss");
    private static Config config;
    private static final Map<String, Long> recentMutes = new HashMap<>();
    private static final Map<String, List<Long>> floodTimes = new HashMap<>();
    private static final Map<String, List<String>> floodBodies = new HashMap<>();
    private static final Map<String, List<Long>> symbolTimes = new HashMap<>();
    private static final Map<String, Integer> swearCounts = new HashMap<>();

    private static final Pattern CHAT_LINE = Pattern.compile(
        "^(?:\\[[^\\]]{1,48}]\\s*)*([A-Za-z0-9_]{3,16})\\s*(?:[:»>]\\s*)\\s*(.+)$"
    );
    private static final Pattern URL = Pattern.compile("(?i)(https?://|www\\.|\\.ru\\b|\\.com\\b|\\.net\\b|\\.org\\b|discord\\.gg/)");
    private static final Pattern NONSENSE_SYMBOLS = Pattern.compile("[^\\p{L}\\p{N}\\s]");
    private static final List<String> SWEARS = List.of("бля", "бляд", "сука", "хуй", "хуе", "пизд", "еба", "ебл", "нахуй", "муд");

    @Override
    public void onInitializeClient() {
        loadConfig();
        ClientReceiveMessageEvents.ALLOW_GAME.register((message, overlay) -> {
            if (!overlay) inspectMessage(message);
            return true;
        });
        registerCommands();
        System.out.println("[RaidCube AutoMute] Loaded. Automatic mode: " + config.enabled);
    }

    private static void inspectMessage(Text text) {
        if (config == null || !config.enabled) return;
        String raw = text.getString();
        Matcher matcher = CHAT_LINE.matcher(raw);
        if (!matcher.matches()) return;

        String nick = matcher.group(1);
        String body = matcher.group(2).trim();
        if (nick.equalsIgnoreCase(CLIENT.getSession().getUsername())) return;
        if (config.ignoredPlayers.stream().anyMatch(nick::equalsIgnoreCase)) return;

        String normalized = normalize(body);
        Rule matched = findPhraseRule(normalized);
        if (matched == null) matched = detectDynamicRule(nick, body, normalized);
        if (matched != null) {
            String key = nick.toLowerCase(Locale.ROOT) + "|" + matched.id;
            long now = System.currentTimeMillis();
            if (now - recentMutes.getOrDefault(key, 0L) < config.cooldownSeconds * 1000L) return;
            recentMutes.put(key, now);
            submitMute(nick, matched, raw);
        }
    }

    private static Rule findPhraseRule(String normalized) {
        for (Rule rule : config.rules) {
            if (rule.enabled && rule.phrase != null && !rule.phrase.isBlank()
                    && normalized.contains(normalize(rule.phrase))) return rule;
        }
        return null;
    }

    private static Rule detectDynamicRule(String nick, String body, String normalized) {
        long now = System.currentTimeMillis();
        String player = nick.toLowerCase(Locale.ROOT);

        // 2.1: three messages in a short window with very similar text. Heuristic only.
        List<Long> times = floodTimes.computeIfAbsent(player, k -> new ArrayList<>());
        List<String> bodies = floodBodies.computeIfAbsent(player, k -> new ArrayList<>());
        times.add(now); bodies.add(normalized);
        trimOld(times, bodies, now - 12_000L);
        if (times.size() >= 3 && similarMessages(bodies)) {
            times.clear(); bodies.clear();
            return rule("2.1", "30m", "2.1");
        }

        // 2.1.2: 12+ punctuation/symbol characters in one message.
        long symbols = NONSENSE_SYMBOLS.matcher(body.replaceAll("\\s+", "")).results().count();
        if (symbols >= 12 && body.replaceAll("\\s+", "").length() >= 12) {
            return rule("2.1.2", "30m", "2.1.2");
        }

        // 2.2: at least 50% uppercase letters; abbreviations may be false positives.
        long letters = body.chars().filter(Character::isLetter).count();
        long upper = body.chars().filter(Character::isLetter).filter(Character::isUpperCase).count();
        if (letters >= 6 && upper * 2 >= letters) return rule("2.2", "30m", "2.2");

        // 2.10: count profanity occurrences; per-player rolling count for this session.
        int count = 0;
        String low = body.toLowerCase(Locale.ROOT);
        for (String swear : SWEARS) {
            Matcher m = Pattern.compile(Pattern.quote(swear)).matcher(low);
            while (m.find()) count++;
        }
        int total = swearCounts.getOrDefault(player, 0) + count;
        swearCounts.put(player, total);
        if (total >= 6) {
            swearCounts.put(player, 0);
            return rule("2.10", "30m", "2.10");
        }

        // 2.12: likely external link. Exemptions from the server rule are configurable/limited.
        if (URL.matcher(body).find() && !low.contains("raidcube")) {
            return rule("2.12", "24h", "2.12");
        }
        return null;
    }

    private static boolean similarMessages(List<String> bodies) {
        if (bodies.size() < 3) return false;
        String a = bodies.get(bodies.size()-1);
        int similar = 0;
        for (String b : bodies) if (a.equals(b) || (a.length() > 4 && b.contains(a)) || (b.length() > 4 && a.contains(b))) similar++;
        return similar >= 3;
    }

    private static void trimOld(List<Long> times, List<String> bodies, long cutoff) {
        while (!times.isEmpty() && times.get(0) < cutoff) {
            times.remove(0);
            bodies.remove(0);
        }
    }

    private static Rule rule(String id, String duration, String reason) {
        return new Rule(id, "", duration, reason, true);
    }

    private static String normalize(String input) {
        String s = input.toLowerCase(Locale.ROOT)
            .replace('a','а').replace('e','е').replace('o','о').replace('p','р')
            .replace('c','с').replace('x','х').replace('y','у').replace('k','к')
            .replace('m','м').replace('t','т').replace('b','в').replace('h','н');
        s = s.replaceAll("[^а-яё0-9]", "");
        return s.replaceAll("(.)\\1{2,}", "$1$1");
    }

    private static void submitMute(String nick, Rule rule, String originalMessage) {
        if (CLIENT.player == null || CLIENT.getNetworkHandler() == null) return;
        String command = config.commandTemplate.replace("{player}", nick)
            .replace("{duration}", rule.duration).replace("{reason}", rule.reason);
        if (command.startsWith("/") || command.contains("\n") || command.contains("\r")) {
            CLIENT.player.sendMessage(Text.literal("[AutoMute] Ошибка шаблона команды."), false);
            return;
        }
        saveEvidence(nick, rule, originalMessage, command);
        CLIENT.getNetworkHandler().sendChatCommand(command);
        CLIENT.player.sendMessage(Text.literal("[AutoMute] Отправлена команда для " + nick + " (" + rule.id + "). Доказательство сохранено в папке raidcube-automute-evidence."), false);
    }

    private static void saveEvidence(String nick, Rule rule, String message, String command) {
        try {
            Files.createDirectories(EVIDENCE_DIR);
            String stamp = LocalDateTime.now().format(STAMP);
            String safeNick = nick.replaceAll("[^A-Za-z0-9_]", "_");
            Path evidence = EVIDENCE_DIR.resolve(stamp + "_" + safeNick + "_" + rule.id.replaceAll("[^A-Za-z0-9.-]", "_") + ".txt");
            String content = "Time: " + LocalDateTime.now() + "\nPlayer: " + nick
                + "\nRule: " + rule.id + "\nDuration: " + rule.duration
                + "\nOriginal chat line: " + message + "\nCommand sent: /" + command + "\n";
            Files.writeString(evidence, content, StandardCharsets.UTF_8);
            // Capture the current game screen as a PNG alongside the text evidence.
            // Screenshot API signature can vary between Minecraft mappings; if unavailable, text evidence still remains.
            CLIENT.execute(() -> {
                try {
                    ScreenshotRecorder.saveScreenshot(CLIENT.runDirectory, EVIDENCE_DIR.resolve(stamp + "_" + safeNick + ".png").toFile(),
                        CLIENT.getFramebuffer(), result -> {});
                } catch (Throwable t) {
                    System.err.println("[RaidCube AutoMute] Screenshot failed; text evidence saved: " + t.getMessage());
                }
            });
        } catch (IOException e) {
            System.err.println("[RaidCube AutoMute] Could not save evidence: " + e.getMessage());
        }
    }

    private static void registerCommands() {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> {
            dispatcher.register(ClientCommands.literal("amute")
                .then(ClientCommands.literal("on").executes(ctx -> {
                    config.enabled = true; saveConfig();
                    ctx.getSource().sendFeedback(Text.literal("[AutoMute] Автоматические муты включены"));
                    return 1;
                }))
                .then(ClientCommands.literal("off").executes(ctx -> {
                    config.enabled = false; saveConfig();
                    ctx.getSource().sendFeedback(Text.literal("[AutoMute] Автоматические муты выключены"));
                    return 1;
                }))
                .then(ClientCommands.literal("status").executes(ctx -> {
                    ctx.getSource().sendFeedback(Text.literal("[AutoMute] enabled=" + config.enabled + ", rules=" + config.rules.size()));
                    return 1;
                }))
                .then(ClientCommands.literal("test").then(ClientCommands.argument("text", StringArgumentType.greedyString()).executes(ctx -> {
                    String sample = normalize(StringArgumentType.getString(ctx, "text"));
                    Rule r = findPhraseRule(sample);
                    ctx.getSource().sendFeedback(Text.literal("[AutoMute] " + (r == null ? "Нет совпадения по фразовым правилам" : "Совпадение: " + r.id)));
                    return 1;
                }))));
        });
    }

    private static void loadConfig() {
        try {
            Files.createDirectories(CONFIG_PATH.getParent());
            if (Files.exists(CONFIG_PATH)) config = GSON.fromJson(Files.readString(CONFIG_PATH), Config.class);
            if (config == null) config = Config.defaults();
            if (config.rules == null) config.rules = Config.defaults().rules;
            if (config.ignoredPlayers == null) config.ignoredPlayers = new ArrayList<>();
            saveConfig();
        } catch (Exception e) {
            config = Config.defaults();
            System.err.println("[RaidCube AutoMute] Config error: " + e.getMessage());
        }
    }
    private static void saveConfig() {
        try {
            Files.createDirectories(CONFIG_PATH.getParent());
            Files.writeString(CONFIG_PATH, GSON.toJson(config), StandardCharsets.UTF_8);
        } catch (IOException e) { System.err.println("[RaidCube AutoMute] Save config failed: " + e.getMessage()); }
    }

    private static final class Config {
        boolean enabled = false; // Safe first launch: explicitly enable with /amute on after testing.
        int cooldownSeconds = 60;
        String commandTemplate = "tempmute {player} {duration} {reason}";
        List<String> ignoredPlayers = new ArrayList<>();
        List<Rule> rules = new ArrayList<>();
        static Config defaults() {
            Config c = new Config();
            c.rules.add(new Rule("2.8", "сын шлюхи", "4h", "2.8", true));
            c.rules.add(new Rule("2.8-mother", "мать шлюха", "4h", "2.8", true));
            c.rules.add(new Rule("2.3", "ты дебил", "1h", "2.3", true));
            c.rules.add(new Rule("2.3", "идиот", "1h", "2.3", true));
            c.rules.add(new Rule("2.6", "администрация тупая", "12h", "2.6", true));
            c.rules.add(new Rule("2.7", "raidcube говно", "12h", "2.7", true));
            c.rules.add(new Rule("2.11", "порно", "2h", "2.11", true));
            c.rules.add(new Rule("2.13", "читы", "1h", "2.13", true));
            c.rules.add(new Rule("2.14", "играю на другом проекте", "1h", "2.14", true));
            c.rules.add(new Rule("2.16", "все [группа] плохие", "10h", "2.16", false));
            c.rules.add(new Rule("2.17", "нацизм", "12h", "2.17", true));
            c.rules.add(new Rule("2.1", "ФЛУД_АВТО", "30m", "2.1", false));
            c.rules.add(new Rule("2.1.1", "ЛС_ФЛУД_АВТО", "15m", "2.1.1", false));
            c.rules.add(new Rule("2.1.2", "СИМВОЛЫ_АВТО", "30m", "2.1.2", false));
            c.rules.add(new Rule("2.1.3", "ОРГАНИЗАЦИЯ_ФЛУДА", "15m", "2.1.3", false));
            c.rules.add(new Rule("2.2", "КАПС_АВТО", "30m", "2.2", false));
            c.rules.add(new Rule("2.5", "КРИТИКА_СОТРУДНИКОВ", "30m", "2.5", false));
            c.rules.add(new Rule("2.9", "ДОКСИНГ_АВТО", "permanent", "2.9", false));
            c.rules.add(new Rule("2.10", "МАТ_АВТО", "30m", "2.10", false));
            c.rules.add(new Rule("2.12", "ССЫЛКА_АВТО", "24h", "2.12", false));
            c.rules.add(new Rule("2.15", "ФЕЙК_АДМИН", "24h", "2.15", false));
            c.rules.add(new Rule("2.18", "ВЫПРАШИВАНИЕ", "1h", "2.18", false));
            return c;
        }
    }
    private static final class Rule {
        String id, phrase, duration, reason;
        boolean enabled;
        Rule(String id, String phrase, String duration, String reason, boolean enabled) {
            this.id=id; this.phrase=phrase; this.duration=duration; this.reason=reason; this.enabled=enabled;
        }
    }
}
