package com.aerogroup.mcpanel.aeroguard;

import com.aerogroup.mcpanel.PanelConfig;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;

public final class SecurityAuditEngine {
    public enum Level { PASS, WARNING, CRITICAL }
    private enum PermissionState { PRIVATE, INSECURE, UNREADABLE, NOT_POSIX }

    public record Finding(Level level, String title, String detail) {
        public Finding {
            Objects.requireNonNull(level, "Bulgu seviyesi boş olamaz.");
            Objects.requireNonNull(title, "Bulgu başlığı boş olamaz.");
            Objects.requireNonNull(detail, "Bulgu açıklaması boş olamaz.");
        }
    }

    public record Report(int score, List<Finding> findings) {
        public Report {
            score = Math.max(0, Math.min(100, score));
            findings = findings == null ? List.of() : List.copyOf(findings);
        }

        public String state() {
            return score >= 90 ? "Güçlü" : score >= 70 ? "İyi" : score >= 45 ? "Dikkat" : "Kritik";
        }
    }

    private static final Path DATA = Path.of(System.getProperty("user.home"), ".aeromc-panel").toAbsolutePath().normalize();
    private static final List<String> SENSITIVE = List.of(
            "master-password.properties",
            "auto-exaroton.secret",
            "auto-discord.secret",
            "auto-pterodactyl.secret",
            "exaroton.token",
            "discord-webhook.secret",
            "remote-users.properties",
            "remote-tls.p12",
            "remote-tls.secret",
            "security.log",
            "security.log.1",
            "config.properties"
    );

    private SecurityAuditEngine() { }

    public static Report scan(PanelConfig config) {
        Objects.requireNonNull(config, "Panel yapılandırması boş olamaz.");
        List<Finding> findings = new ArrayList<>();
        int score = 100;

        if (Files.isSymbolicLink(DATA)) {
            score -= 40;
            findings.add(new Finding(Level.CRITICAL, "AeroMC veri klasörü simgesel bağlantı", "Güvenlik kasaları bu klasör altında açılmamalı; gerçek, kullanıcıya özel bir klasör kullan."));
        } else if (Files.exists(DATA, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(DATA, LinkOption.NOFOLLOW_LINKS)) {
            score -= 40;
            findings.add(new Finding(Level.CRITICAL, "AeroMC veri yolu klasör değil", "Veri klasörü konumunda normal bir dosya veya özel düğüm bulunuyor."));
        } else if (Files.exists(DATA, LinkOption.NOFOLLOW_LINKS)) {
            PermissionState dirState = checkPermissions(DATA, true);
            if (dirState == PermissionState.INSECURE) {
                score -= 25;
                findings.add(new Finding(Level.CRITICAL, "AeroMC veri klasörü fazla izinli", "Diğer yerel kullanıcılar ayar ve güvenlik dosyalarına erişebilir."));
            } else if (dirState == PermissionState.UNREADABLE) {
                score -= 25;
                findings.add(new Finding(Level.CRITICAL, "AeroMC veri klasörü izinleri okunamadı", "Klasör izinleri doğrulanamadı; erişim kısıtlarını elle kontrol et."));
            } else if (dirState == PermissionState.NOT_POSIX) {
                findings.add(new Finding(Level.PASS, "Yerel veri klasörü", "Platform POSIX dosya izinlerini kullanmıyor; klasör yolu doğrulandı."));
            } else {
                findings.add(new Finding(Level.PASS, "Yerel veri klasörü", "Klasör izinleri yalnızca sahibi olan kullanıcıyla sınırlandırılmış."));
            }
        } else {
            findings.add(new Finding(Level.PASS, "Yerel veri klasörü", "Veri klasörü henüz oluşturulmamış; simgesel bağlantı tespit edilmedi."));
        }

        for (String name : SENSITIVE) {
            Path file = DATA.resolve(name);
            if (Files.isSymbolicLink(file)) {
                score -= 25;
                findings.add(new Finding(Level.CRITICAL, name, "Güvenlik dosyası simgesel bağlantı; kullanım engellenmeli."));
                continue;
            }
            if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
                continue;
            }
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                score -= 25;
                findings.add(new Finding(Level.CRITICAL, name, "Güvenlik dosyası konumunda normal dosya dışında bir girdi bulunuyor."));
                continue;
            }
            PermissionState fileState = checkPermissions(file, false);
            if (fileState == PermissionState.INSECURE) {
                score -= 12;
                findings.add(new Finding(Level.WARNING, name, "Dosya izinleri yalnızca kullanıcıyla sınırlandırılmamış."));
            } else if (fileState == PermissionState.UNREADABLE) {
                score -= 12;
                findings.add(new Finding(Level.WARNING, name, "Dosya izinleri okunamadı veya erişim reddedildi."));
            }
        }

        Path masterVerifier = DATA.resolve("master-password.properties");
        if (!Files.isSymbolicLink(masterVerifier) && Files.isRegularFile(masterVerifier, LinkOption.NOFOLLOW_LINKS)) {
            findings.add(new Finding(Level.PASS, "Ana parola doğrulayıcısı", "Ana parola düz metin yerine PBKDF2-HMAC-SHA256 doğrulayıcısı olarak saklanıyor."));
        }

        if (config.isAutomaticCredentialVaultEnabled()) {
            findings.add(new Finding(Level.PASS, "Kimlik kasası", "Gizli bilgiler cihaz ve kullanıcı bağlı AES-256-GCM kasasında tutuluyor."));
            score -= 5;
            findings.add(new Finding(Level.WARNING, "İşletim sistemi anahtar zinciri", "Cihaz kasası şifreli ve izinleri sınırlı; ancak henüz Windows Credential Manager, macOS Keychain veya Linux Secret Service kullanmıyor."));
        } else {
            score -= 8;
            findings.add(new Finding(Level.WARNING, "Kimlik kasası kapalı", "API anahtarı ve webhook her oturumda elle giriliyor; otomatik güvenli kasa kullanılmıyor."));
        }

        if (config.isAutomaticUpdateCheckEnabled()) {
            findings.add(new Finding(Level.PASS, "Güncelleme denetimi", "Yeni güvenlik sürümleri açılışta kontrol ediliyor."));
        } else {
            score -= 6;
            findings.add(new Finding(Level.WARNING, "Otomatik güncelleme kontrolü kapalı", "Güvenlik düzeltmeleri gecikebilir."));
        }

        Path jar = config.getServerJar();
        if (jar != null) {
            try {
                SafePathGuard.serverJar(jar);
                findings.add(new Finding(Level.PASS, "Sunucu JAR yolu", "Gerçek dosya doğrulandı; simgesel bağlantı kullanılmıyor."));
            } catch (IOException error) {
                score -= 20;
                findings.add(new Finding(Level.CRITICAL, "Sunucu JAR yolu güvensiz", Objects.toString(error.getMessage(), "Sunucu JAR yolu doğrulanamadı.")));
            }
        }

        Path remoteUsers = DATA.resolve("remote-users.properties");
        Path remoteTls = DATA.resolve("remote-tls.p12");
        if (!Files.isSymbolicLink(remoteUsers) && Files.exists(remoteUsers, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(remoteTls) || !Files.isRegularFile(remoteTls, LinkOption.NOFOLLOW_LINKS)) {
                score -= 20;
                findings.add(new Finding(Level.CRITICAL, "Uzaktan erişim TLS deposu eksik", "Uzaktan erişim kullanıcıları tanımlı ancak geçerli bir TLS sertifika deposu bulunamadı."));
            } else {
                score -= 4;
                findings.add(new Finding(Level.WARNING, "Uzaktan erişim kullanıcıları mevcut", "HTTPS/TLS trafiği etkin; yine de yalnızca güvenilen yerel ağda aç, sertifika parmak izini doğrula ve güçlü parola kullan."));
            }
        }

        findings.add(new Finding(Level.WARNING, "Güncelleme yayın imzası", "SHA-256 bütünlük doğrulaması etkin; yayıncı kimliğini kanıtlayan sabitlenmiş Ed25519 anahtarı henüz yapılandırılmadı."));
        score -= 7;

        return new Report(score, findings);
    }

    public static synchronized int hardenPermissions() throws IOException {
        if (Files.isSymbolicLink(DATA)) {
            throw new IOException("AeroMC veri klasörü simgesel bağlantı olamaz.");
        }
        if (Files.exists(DATA, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isDirectory(DATA, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("AeroMC veri klasörü yolunda normal bir dosya bulunuyor.");
            }
        } else if (isPosix(DATA)) {
            FileAttribute<Set<PosixFilePermission>> attr =
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"));
            Files.createDirectories(DATA, attr);
        } else {
            Files.createDirectories(DATA);
        }

        if (Files.isSymbolicLink(DATA) || !Files.isDirectory(DATA, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("AeroMC veri klasörü güvenli biçimde doğrulanamadı.");
        }

        int changed = 0;
        changed += restrict(DATA, true) ? 1 : 0;
        for (String name : SENSITIVE) {
            Path file = DATA.resolve(name);
            if (Files.isSymbolicLink(file)) {
                throw new IOException("Güvenlik dosyası simgesel bağlantı olamaz: " + name);
            }
            if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
                if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("Güvenlik dosyası normal dosya değil: " + name);
                }
                changed += restrict(file, false) ? 1 : 0;
            }
        }
        return changed;
    }

    private static PermissionState checkPermissions(Path path, boolean directory) {
        try {
            Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS);
            Set<PosixFilePermission> expected = directory
                    ? PosixFilePermissions.fromString("rwx------")
                    : PosixFilePermissions.fromString("rw-------");
            return permissions.equals(expected) ? PermissionState.PRIVATE : PermissionState.INSECURE;
        } catch (UnsupportedOperationException ignored) {
            return PermissionState.NOT_POSIX;
        } catch (IOException | SecurityException ignored) {
            return PermissionState.UNREADABLE;
        }
    }

    private static boolean restrict(Path path, boolean directory) throws IOException {
        try {
            Set<PosixFilePermission> expected = directory
                    ? PosixFilePermissions.fromString("rwx------")
                    : PosixFilePermissions.fromString("rw-------");
            if (Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS).equals(expected)) {
                return false;
            }
            Files.setPosixFilePermissions(path, expected);
            return true;
        } catch (UnsupportedOperationException ignored) {
            return false;
        }
    }

    private static boolean isPosix(Path path) {
        try {
            Path target = Files.exists(path, LinkOption.NOFOLLOW_LINKS) ? path : path.getParent();
            while (target != null && !Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                target = target.getParent();
            }
            return target != null && Files.getFileStore(target).supportsFileAttributeView("posix");
        } catch (IOException | SecurityException ignored) {
            return false;
        }
    }
}
