package net.chatguard;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import io.papermc.paper.event.player.AsyncChatEvent;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.command.TabExecutor;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.SignChangeEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * ChatGuard: otomatik kufur ve baska sunucu reklami (IP, alan adi, link, Discord daveti) engelleyici.
 * Yetkililere bildirim gonderir, tekrarlayan ihlallerde otomatik susturur ya da atar.
 * Folia uyumludur: sohbet olayi asenkron calisir, atma islemi oyuncunun kendi zamanlayicisiyla yapilir.
 */
public class ChatGuard extends JavaPlugin implements Listener, TabExecutor {

    private static final LegacyComponentSerializer LEGACY =
            LegacyComponentSerializer.builder().character('&').hexColors().build();
    private static final PlainTextComponentSerializer PLAIN = PlainTextComponentSerializer.plainText();

    private static final class Strike {
        int count;
        long last;
    }

    private record Step(String action, int seconds) { }

    private final AtomicReference<Detector> detector = new AtomicReference<>();
    private final Map<UUID, Strike> strikes = new ConcurrentHashMap<>();
    private final Map<UUID, Long> mutedUntil = new ConcurrentHashMap<>();
    private final Map<Integer, Step> steps = new TreeMap<>();
    private final Set<String> commandSet = new HashSet<>();

    private YamlConfiguration messages = new YamlConfiguration();

    private volatile boolean enabled = true;
    private volatile boolean checkChat = true;
    private volatile boolean checkCommands = true;
    private volatile boolean checkSigns = true;
    private volatile boolean punishmentEnabled = true;
    private volatile int resetSeconds = 600;
    private volatile boolean notifyEnabled = true;
    private volatile boolean notifyProfanity = true;
    private volatile boolean notifyAdvertising = true;
    private volatile boolean notifyConsole = true;
    private volatile boolean bypassEnabled = true;
    private volatile boolean bypassOp = true;

    // ------------------------------------------------------------------ yasam dongusu

    @Override
    public void onEnable() {
        saveDefaultConfig();
        loadSettings();

        PluginCommand cmd = getCommand("chatguard");
        if (cmd != null) {
            cmd.setExecutor(this);
            cmd.setTabCompleter(this);
        }
        getServer().getPluginManager().registerEvents(this, this);
        getLogger().info("ChatGuard etkinlestirildi.");
    }

    // ------------------------------------------------------------------ ayarlar ve mesajlar

    private void loadSettings() {
        reloadConfig();
        loadMessages();
        FileConfiguration c = getConfig();

        enabled = c.getBoolean("settings.enabled", true);
        checkChat = c.getBoolean("settings.check-chat", true);
        checkCommands = c.getBoolean("settings.check-commands", true);
        checkSigns = c.getBoolean("settings.check-signs", true);

        commandSet.clear();
        for (String cmd : c.getStringList("settings.commands")) {
            commandSet.add(cmd.toLowerCase(Locale.ROOT));
        }

        Detector.Settings ds = new Detector.Settings();
        ds.profanity = c.getBoolean("profanity.enabled", true);
        ds.fuzzy = c.getBoolean("profanity.fuzzy", true);
        ds.fuzzyMinLength = Math.max(4, c.getInt("profanity.fuzzy-min-length", 6));
        ds.exact = new ArrayList<>(c.getStringList("profanity.exact"));
        ds.roots = new ArrayList<>(c.getStringList("profanity.roots"));
        ds.whitelist = new ArrayList<>(c.getStringList("profanity.whitelist"));
        ds.advertising = c.getBoolean("advertising.enabled", true);
        ds.blockIps = c.getBoolean("advertising.block-ips", true);
        ds.blockDomains = c.getBoolean("advertising.block-domains", true);
        ds.blockLinks = c.getBoolean("advertising.block-links", true);
        ds.blockDiscord = c.getBoolean("advertising.block-discord-invites", true);
        ds.allowed = new ArrayList<>(c.getStringList("advertising.allowed"));
        ds.tlds = new ArrayList<>(c.getStringList("advertising.tlds"));
        detector.set(new Detector(ds));

        punishmentEnabled = c.getBoolean("punishment.enabled", true);
        resetSeconds = Math.max(10, c.getInt("punishment.reset-after-seconds", 600));
        steps.clear();
        ConfigurationSection sec = c.getConfigurationSection("punishment.steps");
        if (sec != null) {
            for (String key : sec.getKeys(false)) {
                try {
                    int n = Integer.parseInt(key);
                    String action = sec.getString(key + ".action", "mute").toLowerCase(Locale.ROOT);
                    int seconds = Math.max(1, sec.getInt(key + ".seconds", 60));
                    steps.put(n, new Step(action, seconds));
                } catch (NumberFormatException ex) {
                    getLogger().warning("Gecersiz ceza basamagi atlandi: " + key);
                }
            }
        }

        notifyEnabled = c.getBoolean("notify.enabled", true);
        notifyProfanity = c.getBoolean("notify.profanity", true);
        notifyAdvertising = c.getBoolean("notify.advertising", true);
        notifyConsole = c.getBoolean("notify.console", true);

        // OP bypass: OP oyuncular filtre ve otomatik susturma/atma cezalarından muaf olur.
        bypassEnabled = c.getBoolean("bypass.enabled", true);
        bypassOp = c.getBoolean("bypass.op", true);
    }

    private void loadMessages() {
        File file = new File(getDataFolder(), "messages.yml");
        if (!file.exists()) {
            saveResource("messages.yml", false);
        }
        messages = YamlConfiguration.loadConfiguration(file);
        try (InputStream in = getResource("messages.yml")) {
            if (in != null) {
                messages.setDefaults(YamlConfiguration.loadConfiguration(new InputStreamReader(in, StandardCharsets.UTF_8)));
            }
        } catch (IOException ex) {
            getLogger().warning("Varsayilan mesajlar okunamadi: " + ex.getMessage());
        }
    }

    private String msg(String path) {
        String s = messages.getString(path);
        return s == null ? "" : s;
    }

    private Component comp(String text) {
        return LEGACY.deserialize(text).decoration(TextDecoration.ITALIC, false);
    }

    private String fill(String s, String... kv) {
        for (int i = 0; i + 1 < kv.length; i += 2) {
            s = s.replace("%" + kv[i] + "%", kv[i + 1]);
        }
        return s;
    }

    private void send(CommandSender to, String key, String... kv) {
        to.sendMessage(comp(fill(msg("prefix") + " " + msg("messages." + key), kv)));
    }

    /** Oyuncudan gelen metin renk kodu olarak yorumlanmasin diye & ve § temizlenir. */
    private static String safe(String s) {
        return s.replace('&', ' ').replace('§', ' ');
    }

    private String formatTime(long seconds) {
        if (seconds >= 60) {
            long m = seconds / 60;
            long r = seconds % 60;
            return m + " " + msg("labels.minute") + (r > 0 ? " " + r + " " + msg("labels.second") : "");
        }
        return seconds + " " + msg("labels.second");
    }

    // ------------------------------------------------------------------ ihlal isleme

    private boolean isBypassed(Player p) {
        return p.hasPermission("chatguard.bypass")
                || (bypassEnabled && bypassOp && p.isOp());
    }

    private boolean muteBlocks(Player p) {
        Long until = mutedUntil.get(p.getUniqueId());
        if (until == null) {
            return false;
        }
        long left = (until - System.currentTimeMillis() + 999) / 1000;
        if (left <= 0) {
            mutedUntil.remove(p.getUniqueId());
            return false;
        }
        send(p, "muted-active", "time", formatTime(left));
        return true;
    }

    private int addStrike(UUID id) {
        long now = System.currentTimeMillis();
        long window = resetSeconds * 1000L;
        Strike st = strikes.compute(id, (k, v) -> {
            Strike s = (v == null || now - v.last > window) ? new Strike() : v;
            s.count++;
            s.last = now;
            return s;
        });
        return st.count;
    }

    private void handleViolation(Player p, Detector.Result r, String original, String source) {
        boolean prof = r.type() == Detector.Type.PROFANITY;
        send(p, prof ? "blocked-profanity" : "blocked-advertising");

        String punishment = "";
        if (punishmentEnabled) {
            int count = addStrike(p.getUniqueId());
            Step step = steps.get(count);
            if (step == null) {
                send(p, "strike-warning", "count", String.valueOf(count));
            } else if (step.action().equals("kick")) {
                punishment = msg("labels.action-kick");
                p.getScheduler().run(this, task -> p.kick(comp(msg("messages.kicked"))), null);
            } else {
                long until = System.currentTimeMillis() + step.seconds() * 1000L;
                mutedUntil.put(p.getUniqueId(), until);
                String time = formatTime(step.seconds());
                punishment = fill(msg("labels.action-mute"), "time", time);
                send(p, "muted", "time", time);
            }
        }
        notifyStaff(p, r, original, source, punishment);
    }

    private void notifyStaff(Player offender, Detector.Result r, String original, String source, String punishment) {
        boolean prof = r.type() == Detector.Type.PROFANITY;
        if (!notifyEnabled || (prof && !notifyProfanity) || (!prof && !notifyAdvertising)) {
            return;
        }
        String sourceLabel = msg("labels.source-" + source);
        String line = fill(msg("prefix") + " " + msg("messages." + (prof ? "staff-profanity" : "staff-advertising")),
                "player", offender.getName(),
                "source", sourceLabel,
                "method", safe(r.detail()),
                "match", safe(r.match()));
        Component hover = comp(msg("messages.staff-hover")).append(Component.text(original, NamedTextColor.WHITE));
        Component main = comp(line).hoverEvent(HoverEvent.showText(hover));

        Component extra = null;
        if (!punishment.isEmpty()) {
            extra = comp(fill(msg("prefix") + " " + msg("messages.staff-punished"),
                    "player", offender.getName(), "action", punishment));
        }

        for (Player staff : Bukkit.getOnlinePlayers()) {
            if (staff.hasPermission("chatguard.notify")) {
                staff.sendMessage(main);
                if (extra != null) {
                    staff.sendMessage(extra);
                }
            }
        }
        if (notifyConsole) {
            getLogger().info(offender.getName() + " engellendi [" + r.type() + "/" + source + "/" + r.detail()
                    + (punishment.isEmpty() ? "" : "/" + PLAIN.serialize(comp(punishment))) + "]: " + original);
        }
    }

    // ------------------------------------------------------------------ olaylar

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onChat(AsyncChatEvent e) {
        if (!enabled || !checkChat) {
            return;
        }
        Player p = e.getPlayer();
        if (isBypassed(p)) {
            return;
        }
        if (muteBlocks(p)) {
            e.setCancelled(true);
            return;
        }
        String text = PLAIN.serialize(e.message());
        Detector.Result r = detector.get().check(text);
        if (r == null) {
            return;
        }
        e.setCancelled(true);
        handleViolation(p, r, text, "chat");
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onCommand(PlayerCommandPreprocessEvent e) {
        if (!enabled || !checkCommands) {
            return;
        }
        Player p = e.getPlayer();
        if (isBypassed(p)) {
            return;
        }
        String raw = e.getMessage();
        if (raw.length() < 2) {
            return;
        }
        String[] parts = raw.substring(1).split("\\s+", 2);
        String label = parts[0].toLowerCase(Locale.ROOT);
        int colon = label.indexOf(':');
        if (colon >= 0) {
            label = label.substring(colon + 1);
        }
        if (!commandSet.contains(label) || parts.length < 2) {
            return;
        }
        if (muteBlocks(p)) {
            e.setCancelled(true);
            return;
        }
        Detector.Result r = detector.get().check(parts[1]);
        if (r == null) {
            return;
        }
        e.setCancelled(true);
        handleViolation(p, r, raw, "command");
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onSign(SignChangeEvent e) {
        if (!enabled || !checkSigns) {
            return;
        }
        Player p = e.getPlayer();
        if (isBypassed(p)) {
            return;
        }
        StringBuilder sb = new StringBuilder();
        for (Component line : e.lines()) {
            sb.append(PLAIN.serialize(line)).append(' ');
        }
        String text = sb.toString().trim();
        Detector.Result r = detector.get().check(text);
        if (r == null) {
            return;
        }
        e.setCancelled(true);
        handleViolation(p, r, text, "sign");
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        // Susturma suresi dolana kadar cikip girse de devam eder; sadece ceza sayaci zamanla sifirlanir.
        UUID id = e.getPlayer().getUniqueId();
        Strike st = strikes.get(id);
        if (st != null && System.currentTimeMillis() - st.last > resetSeconds * 1000L) {
            strikes.remove(id);
        }
    }

    // ------------------------------------------------------------------ komutlar

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length == 0 || args[0].equalsIgnoreCase("help") || args[0].equalsIgnoreCase("yardim")) {
            sendHelp(sender);
            return true;
        }
        if (!sender.hasPermission("chatguard.admin")) {
            send(sender, "no-permission");
            return true;
        }

        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "reload" -> {
                loadSettings();
                send(sender, "reloaded");
            }
            case "test" -> {
                if (args.length < 2) {
                    send(sender, "usage-test");
                    return true;
                }
                String text = String.join(" ", java.util.Arrays.copyOfRange(args, 1, args.length));
                Detector.Result r = detector.get().check(text);
                if (r == null) {
                    send(sender, "test-clean");
                } else {
                    send(sender, "test-blocked",
                            "type", msg("labels.type-" + r.type().name().toLowerCase(Locale.ROOT)),
                            "match", safe(r.match()), "method", safe(r.detail()));
                }
            }
            case "strikes" -> {
                Player target = args.length >= 2 ? Bukkit.getPlayerExact(args[1]) : null;
                if (target == null) {
                    send(sender, "player-not-found");
                    return true;
                }
                Strike st = strikes.get(target.getUniqueId());
                Long until = mutedUntil.get(target.getUniqueId());
                long left = until == null ? 0 : Math.max(0, (until - System.currentTimeMillis() + 999) / 1000);
                send(sender, "strikes-info", "player", target.getName(),
                        "count", String.valueOf(st == null ? 0 : st.count),
                        "mute", left > 0 ? formatTime(left) : msg("labels.none"));
            }
            case "clear" -> {
                Player target = args.length >= 2 ? Bukkit.getPlayerExact(args[1]) : null;
                if (target == null) {
                    send(sender, "player-not-found");
                    return true;
                }
                strikes.remove(target.getUniqueId());
                mutedUntil.remove(target.getUniqueId());
                send(sender, "strikes-cleared", "player", target.getName());
            }
            default -> sendHelp(sender);
        }
        return true;
    }

    private void sendHelp(CommandSender sender) {
        String[] lines = msg("messages.help").split("\n");
        for (int i = 0; i < lines.length; i++) {
            String prefix = i == 0 ? msg("prefix") + " " : "";
            sender.sendMessage(comp(prefix + lines[i]));
        }
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        List<String> out = new ArrayList<>();
        if (!sender.hasPermission("chatguard.admin")) {
            return out;
        }
        if (args.length == 1) {
            String typed = args[0].toLowerCase(Locale.ROOT);
            for (String o : List.of("reload", "test", "strikes", "clear", "help")) {
                if (o.startsWith(typed)) {
                    out.add(o);
                }
            }
        } else if (args.length == 2 && (args[0].equalsIgnoreCase("strikes") || args[0].equalsIgnoreCase("clear"))) {
            String typed = args[1].toLowerCase(Locale.ROOT);
            for (Player p : Bukkit.getOnlinePlayers()) {
                if (p.getName().toLowerCase(Locale.ROOT).startsWith(typed)) {
                    out.add(p.getName());
                }
            }
        }
        return out;
    }
}
