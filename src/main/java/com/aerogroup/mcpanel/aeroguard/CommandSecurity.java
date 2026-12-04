package com.aerogroup.mcpanel.aeroguard;

import java.util.*;

public final class CommandSecurity {
    public enum Risk { SAFE, SENSITIVE, CRITICAL }
    public record Assessment(String command, String root, Risk risk, String reason) {
        public boolean needsConfirmation() { return risk != Risk.SAFE; }
    }

    private static final Set<String> CRITICAL = Set.of(
            "stop", "restart", "end", "op", "deop", "ban", "ban-ip", "pardon", "pardon-ip",
            "reload", "save-off", "save-on", "fill", "clone", "setblock", "kill", "clear",
            "data", "execute", "function", "forceload", "schedule", "place", "setidletimeout",
            "defaultgamemode", "datapack", "debug", "perf", "jfr", "tick",
            "lp", "luckperms", "pex", "permissions", "sudo", "plugman", "mv", "multiverse", "authme"
    );

    private static final Set<String> SENSITIVE = Set.of(
            "kick", "whitelist", "gamerule", "gamemode", "difficulty", "give", "tp", "teleport",
            "worldborder", "time", "weather", "save-all", "spreadplayers", "team", "attribute",
            "item", "loot", "ride", "tellraw", "title", "bossbar", "scoreboard", "spark"
    );

    private static final Set<String> SAFE_READ_ONLY = Set.of(
            "list", "tps", "mspt", "version", "ver", "about", "plugins", "pl", "seed", "help", "?", "ping", "banlist"
    );

    private static final Set<String> REMOTE_READ_ONLY = Set.of("list", "tps", "mspt", "version");

    private CommandSecurity() { }

    public static Assessment assess(String value) {
        String raw = Objects.toString(value, "").strip();
        if (raw.isEmpty() || raw.length() > 300 || containsFormatControl(raw)) {
            throw new IllegalArgumentException("Komut boş, çok uzun veya görünmez kontrol karakteri içeriyor.");
        }

        boolean doubleSlash = raw.startsWith("//");
        String command = raw;
        while (command.startsWith("/")) {
            command = command.substring(1).strip();
        }
        if (command.isEmpty()) {
            throw new IllegalArgumentException("Komut boş olamaz.");
        }

        String token = command.split("\\s+", 2)[0].toLowerCase(Locale.ROOT);
        if (token.length() > 64 || !token.matches("(?:[a-z0-9_.-]+:)?(?:[a-z0-9_.-]+|\\?)")) {
            throw new IllegalArgumentException("Komut adı geçersiz karakter içeriyor.");
        }

        String root = token.contains(":") ? token.substring(token.lastIndexOf(':') + 1) : token;

        if (doubleSlash) {
            return new Assessment(command, root, Risk.CRITICAL, "Çift eğik çizgi (bölge düzenleme) komutu dünya verisini topluca değiştirebilir.");
        }
        if (CRITICAL.contains(root) || (root.equals("whitelist") && command.toLowerCase(Locale.ROOT).matches("(?:[a-z0-9_.-]+:)?whitelist\\s+(?:off|remove)(?:\\s.*)?"))) {
            return new Assessment(command, root, Risk.CRITICAL, "Sunucunun çalışmasını, yetkileri veya dünya verisini kalıcı biçimde değiştirebilir.");
        }
        if (SENSITIVE.contains(root)) {
            return new Assessment(command, root, Risk.SENSITIVE, "Oyuncuları veya sunucu ayarlarını etkileyebilir.");
        }
        if (SAFE_READ_ONLY.contains(root)) {
            return new Assessment(command, root, Risk.SAFE, "Onaylı salt okunur veya düşük riskli komut.");
        }
        return new Assessment(command, root, Risk.SENSITIVE, "Tanımlı salt okunur listede olmayan eklenti veya özel komut; onay gerektirir.");
    }

    public static String requireRemoteGeneric(String value) {
        Assessment assessment = assess(value);
        if (assessment.risk() != Risk.SAFE || !REMOTE_READ_ONLY.contains(assessment.root())) {
            throw new SecurityException("Uzaktan genel komut alanı yalnızca onaylı salt okunur komutları kabul eder.");
        }
        return assessment.command();
    }

    public static String playerName(String value) {
        String clean = Objects.toString(value, "").strip();
        if (!clean.matches("[A-Za-z0-9_]{1,16}")) {
            throw new IllegalArgumentException("Oyuncu adı yalnızca harf, rakam ve alt çizgi içerebilir.");
        }
        return clean;
    }

    public static String singleLine(String value, int max) {
        if (max <= 0) {
            throw new IllegalArgumentException("Maksimum karakter sınırı sıfırdan büyük olmalıdır.");
        }
        String clean = Objects.toString(value, "").replace('\r', ' ').replace('\n', ' ').strip();
        if (clean.length() > max || containsFormatControl(clean)) {
            throw new IllegalArgumentException("Metin çok uzun veya görünmez kontrol karakteri içeriyor.");
        }
        return clean;
    }

    private static boolean containsFormatControl(String value) {
        return value.codePoints().anyMatch(codePoint ->
                Character.isISOControl(codePoint) || Character.getType(codePoint) == Character.FORMAT);
    }
}
