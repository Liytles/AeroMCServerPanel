package com.aerogroup.mcpanel.aeroguard;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.*;

public final class DeviceCredentialStore {
    public enum Kind {
        EXAROTON("exaroton", "auto-exaroton.secret"),
        DISCORD("discord", "auto-discord.secret"),
        PTERODACTYL("pterodactyl", "auto-pterodactyl.secret");

        private final String purpose;
        private final String fileName;
        Kind(String purpose, String fileName) { this.purpose = purpose; this.fileName = fileName; }
    }

    private static final Path DIRECTORY = Path.of(System.getProperty("user.home"), ".aeromc-panel");
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int ITERATIONS = 600_000;
    private static final int MIN_ITERATIONS = 100_000;
    private static final int MAX_ITERATIONS = 1_000_000;
    private static final long MAX_VAULT_BYTES = 64 * 1024;
    private static final int MAX_SECRET_BYTES = 32 * 1024;

    private DeviceCredentialStore() { }

    public static boolean exists(Kind kind) {
        if (kind == null) return false;
        Path target = file(kind);
        return !Files.isSymbolicLink(DIRECTORY)
                && Files.isDirectory(DIRECTORY, LinkOption.NOFOLLOW_LINKS)
                && !Files.isSymbolicLink(target)
                && Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS);
    }

    public static void save(Kind kind, String value) throws Exception {
        Objects.requireNonNull(kind, "Kasa türü boş olamaz.");
        save(file(kind), kind.purpose, value, deviceFingerprint());
    }

    public static String load(Kind kind) throws Exception {
        Objects.requireNonNull(kind, "Kasa türü boş olamaz.");
        return load(file(kind), kind.purpose, deviceFingerprint());
    }

    public static void delete(Kind kind) throws IOException {
        if (kind == null) return;
        Path target = file(kind);
        if (Files.exists(DIRECTORY, LinkOption.NOFOLLOW_LINKS)) {
            requireSafeDirectory(DIRECTORY);
        }
        if (Files.isSymbolicLink(target)) {
            throw new IOException("Simgesel bağlantı olan kasa dosyası silinmedi.");
        }
        Files.deleteIfExists(target);
    }

    public static void deleteAll() throws IOException {
        IOException failure = null;
        for (Kind kind : Kind.values()) {
            try {
                delete(kind);
            } catch (IOException error) {
                failure = error;
            }
        }
        if (failure != null) throw failure;
    }

    public static void save(Path file, String purpose, String value, String fingerprint) throws Exception {
        if (file == null) throw new IOException("Kimlik kasası dosya yolu boş.");
        if (purpose == null || purpose.isBlank()) throw new IllegalArgumentException("Kasa kullanım amacı boş olamaz.");
        if (fingerprint == null || fingerprint.isBlank()) throw new IllegalArgumentException("Cihaz parmak izi boş olamaz.");
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Gizli bilgi boş olamaz.");

        byte[] clearValue = value.getBytes(StandardCharsets.UTF_8);
        if (clearValue.length > MAX_SECRET_BYTES) {
            Arrays.fill(clearValue, (byte) 0);
            throw new IllegalArgumentException("Gizli bilgi güvenli boyut sınırını aştı.");
        }

        Path normalizedFile = file.toAbsolutePath().normalize();
        Path parent = normalizedFile.getParent();
        if (parent == null) throw new IOException("Kimlik kasası üst dizini belirlenemedi.");

        byte[] salt = random(16);
        byte[] iv = random(12);
        byte[] encrypted = null;
        Properties properties = new Properties();
        try {
            SecretKey key = derive(fingerprint, purpose, salt, ITERATIONS);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, iv));
            cipher.updateAAD(aad(purpose));
            encrypted = cipher.doFinal(clearValue);

            properties.setProperty("version", "1");
            properties.setProperty("iterations", Integer.toString(ITERATIONS));
            properties.setProperty("salt", Base64.getEncoder().encodeToString(salt));
            properties.setProperty("iv", Base64.getEncoder().encodeToString(iv));
            properties.setProperty("data", Base64.getEncoder().encodeToString(encrypted));

            ensureSecureDirectory(parent);
            if (Files.isSymbolicLink(normalizedFile)) {
                throw new IOException("Kimlik kasası simgesel bağlantı olamaz.");
            }

            Path temporary = createSecureTempFile(parent);
            try {
                try (var writer = Files.newBufferedWriter(temporary, StandardCharsets.UTF_8)) {
                    properties.store(writer, "AeroMC device-bound credential");
                }
                restrict(temporary, "rw-------");
                try {
                    Files.move(temporary, normalizedFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException ignored) {
                    Files.move(temporary, normalizedFile, StandardCopyOption.REPLACE_EXISTING);
                }
                restrict(normalizedFile, "rw-------");
            } finally {
                Files.deleteIfExists(temporary);
            }
        } finally {
            properties.clear();
            Arrays.fill(clearValue, (byte) 0);
            Arrays.fill(salt, (byte) 0);
            Arrays.fill(iv, (byte) 0);
            if (encrypted != null) Arrays.fill(encrypted, (byte) 0);
        }
    }

    public static String load(Path file, String purpose, String fingerprint) throws Exception {
        if (file == null) throw new IOException("Kimlik kasası dosya yolu boş.");
        if (purpose == null || purpose.isBlank()) throw new IllegalArgumentException("Kasa kullanım amacı boş olamaz.");
        if (fingerprint == null || fingerprint.isBlank()) throw new IllegalArgumentException("Cihaz parmak izi boş olamaz.");

        Path normalizedFile = file.toAbsolutePath().normalize();
        if (Files.isSymbolicLink(normalizedFile) || !Files.isRegularFile(normalizedFile, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Kimlik kasası dosyası geçersiz.");
        }
        requireSafeDirectory(normalizedFile.getParent());
        if (Files.size(normalizedFile) > MAX_VAULT_BYTES) {
            throw new IOException("Kimlik kasası dosyası güvenli boyut sınırını aştı.");
        }

        Properties properties = new Properties();
        try (var stream = Files.newInputStream(normalizedFile, LinkOption.NOFOLLOW_LINKS);
             var reader = new InputStreamReader(stream, StandardCharsets.UTF_8)) {
            properties.load(reader);
        }

        if (!"1".equals(required(properties, "version"))) {
            throw new IOException("Kimlik kasası sürümü desteklenmiyor.");
        }

        int iterations;
        try {
            iterations = Integer.parseInt(required(properties, "iterations").trim());
        } catch (NumberFormatException error) {
            throw new IOException("Kimlik kasası iterasyon bilgisi bozuk.", error);
        }

        byte[] salt;
        byte[] iv;
        byte[] encrypted;
        try {
            salt = Base64.getDecoder().decode(required(properties, "salt").trim());
            iv = Base64.getDecoder().decode(required(properties, "iv").trim());
            encrypted = Base64.getDecoder().decode(required(properties, "data").trim());
        } catch (IllegalArgumentException error) {
            throw new IOException("Kimlik kasası kodlaması bozuk.", error);
        } finally {
            properties.clear();
        }

        byte[] clear = null;
        try {
            if (iterations < MIN_ITERATIONS || iterations > MAX_ITERATIONS
                    || salt.length != 16 || iv.length != 12
                    || encrypted.length <= 16 || encrypted.length > MAX_SECRET_BYTES + 16) {
                throw new IOException("Kimlik kasası güvenlik parametreleri geçersiz.");
            }
            SecretKey key = derive(fingerprint, purpose, salt, iterations);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, iv));
            cipher.updateAAD(aad(purpose));
            clear = cipher.doFinal(encrypted);
            String result = new String(clear, StandardCharsets.UTF_8);
            if (result.isBlank()) {
                throw new IOException("Kimlik kasası içeriği boş.");
            }
            return result;
        } finally {
            Arrays.fill(salt, (byte) 0);
            Arrays.fill(iv, (byte) 0);
            Arrays.fill(encrypted, (byte) 0);
            if (clear != null) Arrays.fill(clear, (byte) 0);
        }
    }

    private static Path file(Kind kind) {
        return DIRECTORY.resolve(Objects.requireNonNull(kind).fileName);
    }

    private static SecretKey derive(String fingerprint, String purpose, byte[] salt, int iterations) throws Exception {
        char[] input = (fingerprint + "\u0000AeroMC\u0000" + purpose).toCharArray();
        PBEKeySpec spec = new PBEKeySpec(input, salt, iterations, 256);
        byte[] encoded = null;
        try {
            encoded = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
            return new SecretKeySpec(encoded, "AES");
        } finally {
            Arrays.fill(input, '\0');
            spec.clearPassword();
            if (encoded != null) Arrays.fill(encoded, (byte) 0);
        }
    }

    private static byte[] aad(String purpose) {
        return ("AeroMC/device-vault/v1/" + purpose).getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] random(int size) {
        byte[] value = new byte[size];
        RANDOM.nextBytes(value);
        return value;
    }

    private static String required(Properties values, String key) throws IOException {
        String value = values.getProperty(key);
        if (value == null || value.isBlank()) throw new IOException("Kimlik kasası bozuk.");
        return value;
    }

    private static void ensureSecureDirectory(Path directory) throws IOException {
        if (Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
            requireSafeDirectory(directory);
        } else if (isPosix(directory.getRoot() != null ? directory.getRoot() : Path.of("."))) {
            FileAttribute<Set<PosixFilePermission>> attr =
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"));
            Files.createDirectories(directory, attr);
        } else {
            Files.createDirectories(directory);
        }
        requireSafeDirectory(directory);
        restrict(directory, "rwx------");
    }

    private static void requireSafeDirectory(Path directory) throws IOException {
        if (directory == null || Files.isSymbolicLink(directory) || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Kimlik kasası klasörü geçersiz veya simgesel bağlantı.");
        }
    }

    private static Path createSecureTempFile(Path parent) throws IOException {
        if (isPosix(parent)) {
            FileAttribute<Set<PosixFilePermission>> attr =
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"));
            return Files.createTempFile(parent, ".aeromc-secret-", ".tmp", attr);
        }
        return Files.createTempFile(parent, ".aeromc-secret-", ".tmp");
    }

    private static void restrict(Path path, String perms) throws IOException {
        if (isPosix(path)) {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(perms));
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

    private static String deviceFingerprint() throws Exception {
        String machine = firstReadable(
                Path.of("/etc/machine-id"),
                Path.of("/var/lib/dbus/machine-id"),
                Path.of("/sys/class/dmi/id/product_uuid")
        );
        if (machine.isBlank()) {
            machine = String.join("|",
                    System.getProperty("os.name", ""),
                    System.getProperty("os.arch", ""),
                    System.getenv().getOrDefault("COMPUTERNAME", ""),
                    System.getenv().getOrDefault("USERDOMAIN", ""),
                    System.getenv().getOrDefault("HOSTNAME", ""),
                    System.getenv().getOrDefault("PROCESSOR_IDENTIFIER", "")
            ).replaceAll("^\\|+|\\|+$", "");
        }
        if (machine.isBlank()) {
            throw new IOException("Cihaz kimliği doğrulanamadı; otomatik kasa güvenli biçimde başlatılamıyor.");
        }
        String identity = machine.strip()
                + "|" + System.getProperty("user.name", "")
                + "|" + Path.of(System.getProperty("user.home")).toAbsolutePath().normalize();
        return Base64.getEncoder().encodeToString(
                MessageDigest.getInstance("SHA-256").digest(identity.getBytes(StandardCharsets.UTF_8))
        );
    }

    private static String firstReadable(Path... files) {
        for (Path file : files) {
            try {
                if (!Files.isSymbolicLink(file) && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                    String value = Files.readString(file, StandardCharsets.UTF_8).trim();
                    if (!value.isBlank()) return value;
                }
            } catch (IOException ignored) { }
        }
        return "";
    }
}
