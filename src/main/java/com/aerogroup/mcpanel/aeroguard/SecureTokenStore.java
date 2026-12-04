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
import java.security.SecureRandom;
import java.util.*;

public final class SecureTokenStore {
    private static final Path DIRECTORY = Path.of(System.getProperty("user.home"), ".aeromc-panel").toAbsolutePath().normalize();
    private static final Path FILE = DIRECTORY.resolve("exaroton.token");
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int VERSION = 2;
    private static final int ITERATIONS = 600_000;
    private static final int MIN_ITERATIONS = 100_000;
    private static final int MAX_ITERATIONS = 1_000_000;
    private static final int MAX_SECRET_BYTES = 16 * 1024;
    private static final long MAX_FILE_BYTES = 64 * 1024;
    private static final byte[] V2_AAD = "AeroMC/manual-token/v2/exaroton".getBytes(StandardCharsets.UTF_8);

    private SecureTokenStore() { }

    public static boolean exists() {
        return !Files.isSymbolicLink(DIRECTORY)
                && Files.isDirectory(DIRECTORY, LinkOption.NOFOLLOW_LINKS)
                && !Files.isSymbolicLink(FILE)
                && Files.isRegularFile(FILE, LinkOption.NOFOLLOW_LINKS);
    }

    public static synchronized void save(String token, char[] password) throws Exception {
        if (token == null || token.isBlank()) {
            throw new IllegalArgumentException("API anahtarı boş olamaz.");
        }
        validatePassword(password);

        byte[] clear = token.getBytes(StandardCharsets.UTF_8);
        if (clear.length > MAX_SECRET_BYTES) {
            Arrays.fill(clear, (byte) 0);
            throw new IllegalArgumentException("API anahtarı güvenli boyut sınırını aştı.");
        }

        byte[] salt = random(16);
        byte[] iv = random(12);
        byte[] encrypted = null;
        Properties values = new Properties();
        try {
            SecretKey key = derive(password, salt, ITERATIONS);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, iv));
            cipher.updateAAD(V2_AAD);
            encrypted = cipher.doFinal(clear);

            values.setProperty("version", Integer.toString(VERSION));
            values.setProperty("kdf", "PBKDF2WithHmacSHA256");
            values.setProperty("cipher", "AES/GCM/NoPadding");
            values.setProperty("iterations", Integer.toString(ITERATIONS));
            values.setProperty("salt", Base64.getEncoder().encodeToString(salt));
            values.setProperty("iv", Base64.getEncoder().encodeToString(iv));
            values.setProperty("data", Base64.getEncoder().encodeToString(encrypted));

            prepareDirectory();
            if (Files.isSymbolicLink(FILE)) {
                throw new IOException("API anahtarı kasası simgesel bağlantı olamaz.");
            }

            Path temporary = createSecureTempFile(DIRECTORY);
            try {
                try (var writer = Files.newBufferedWriter(temporary, StandardCharsets.UTF_8)) {
                    values.store(writer, "AeroGuard V2.3 encrypted credential");
                }
                restrict(temporary, false);
                try {
                    Files.move(temporary, FILE, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException ignored) {
                    Files.move(temporary, FILE, StandardCopyOption.REPLACE_EXISTING);
                }
                restrict(FILE, false);
            } finally {
                Files.deleteIfExists(temporary);
            }
        } finally {
            values.clear();
            Arrays.fill(clear, (byte) 0);
            Arrays.fill(salt, (byte) 0);
            Arrays.fill(iv, (byte) 0);
            if (encrypted != null) Arrays.fill(encrypted, (byte) 0);
        }
    }

    public static synchronized String load(char[] password) throws Exception {
        validatePassword(password);
        if (Files.isSymbolicLink(FILE) || !Files.isRegularFile(FILE, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("API anahtarı kasası geçersiz.");
        }
        requireSafeDirectory(DIRECTORY);
        if (Files.size(FILE) > MAX_FILE_BYTES) {
            throw new IOException("API anahtarı kasası güvenli boyut sınırını aştı.");
        }

        Properties values = new Properties();
        try (var stream = Files.newInputStream(FILE, LinkOption.NOFOLLOW_LINKS);
             var reader = new InputStreamReader(stream, StandardCharsets.UTF_8)) {
            values.load(reader);
        }

        int version;
        int iterations;
        byte[] salt;
        byte[] iv;
        byte[] encrypted;
        try {
            version = integer(values, "version");
            if (version != VERSION) {
                throw new IOException("API anahtarı kasası sürümü desteklenmiyor.");
            }
            if (!"PBKDF2WithHmacSHA256".equals(required(values, "kdf").trim())
                    || !"AES/GCM/NoPadding".equals(required(values, "cipher").trim())) {
                throw new IOException("API anahtarı kasası algoritmaları geçersiz.");
            }
            iterations = integer(values, "iterations");
            salt = decoded(values, "salt");
            iv = decoded(values, "iv");
            encrypted = decoded(values, "data");
        } finally {
            values.clear();
        }

        byte[] clear = null;
        try {
            if (iterations < MIN_ITERATIONS || iterations > MAX_ITERATIONS
                    || salt.length != 16 || iv.length != 12
                    || encrypted.length <= 16 || encrypted.length > MAX_SECRET_BYTES + 16) {
                throw new IOException("API anahtarı kasası güvenlik parametreleri geçersiz.");
            }
            SecretKey key = derive(password, salt, iterations);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, iv));
            cipher.updateAAD(V2_AAD);
            clear = cipher.doFinal(encrypted);
            String result = new String(clear, StandardCharsets.UTF_8);
            if (result.isBlank()) {
                throw new IOException("API anahtarı kasası içeriği boş.");
            }
            return result;
        } finally {
            Arrays.fill(salt, (byte) 0);
            Arrays.fill(iv, (byte) 0);
            Arrays.fill(encrypted, (byte) 0);
            if (clear != null) Arrays.fill(clear, (byte) 0);
        }
    }

    public static synchronized void delete() throws IOException {
        if (Files.exists(DIRECTORY, LinkOption.NOFOLLOW_LINKS)) {
            requireSafeDirectory(DIRECTORY);
        }
        if (Files.isSymbolicLink(FILE)) {
            throw new IOException("Simgesel bağlantı olan kasa dosyası silinmedi.");
        }
        Files.deleteIfExists(FILE);
    }

    private static SecretKey derive(char[] password, byte[] salt, int iterations) throws Exception {
        PBEKeySpec spec = new PBEKeySpec(password, salt, iterations, 256);
        byte[] encoded = null;
        try {
            encoded = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
            return new SecretKeySpec(encoded, "AES");
        } finally {
            spec.clearPassword();
            if (encoded != null) Arrays.fill(encoded, (byte) 0);
        }
    }

    private static void prepareDirectory() throws IOException {
        if (Files.exists(DIRECTORY, LinkOption.NOFOLLOW_LINKS)) {
            requireSafeDirectory(DIRECTORY);
        } else if (isPosix(DIRECTORY.getRoot() != null ? DIRECTORY.getRoot() : Path.of("."))) {
            FileAttribute<Set<PosixFilePermission>> attr =
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"));
            Files.createDirectories(DIRECTORY, attr);
        } else {
            Files.createDirectories(DIRECTORY);
        }
        requireSafeDirectory(DIRECTORY);
        restrict(DIRECTORY, true);
    }

    private static void requireSafeDirectory(Path directory) throws IOException {
        if (directory == null || Files.isSymbolicLink(directory) || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("AeroMC veri klasörü geçersiz veya simgesel bağlantı.");
        }
    }

    private static Path createSecureTempFile(Path parent) throws IOException {
        if (isPosix(parent)) {
            FileAttribute<Set<PosixFilePermission>> attr =
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"));
            return Files.createTempFile(parent, ".aeromc-token-", ".tmp", attr);
        }
        return Files.createTempFile(parent, ".aeromc-token-", ".tmp");
    }

    private static String required(Properties values, String key) throws IOException {
        String value = values.getProperty(key);
        if (value == null || value.isBlank()) {
            throw new IOException("API anahtarı kasası bozuk.");
        }
        return value;
    }

    private static int integer(Properties values, String key) throws IOException {
        try {
            return Integer.parseInt(required(values, key).trim());
        } catch (NumberFormatException error) {
            throw new IOException("API anahtarı kasası sayısal alanı bozuk.", error);
        }
    }

    private static byte[] decoded(Properties values, String key) throws IOException {
        try {
            return Base64.getDecoder().decode(required(values, key).trim());
        } catch (IllegalArgumentException error) {
            throw new IOException("API anahtarı kasası kodlaması bozuk.", error);
        }
    }

    private static byte[] random(int size) {
        byte[] value = new byte[size];
        RANDOM.nextBytes(value);
        return value;
    }

    private static void validatePassword(char[] password) {
        if (password == null || password.length < 12) {
            throw new IllegalArgumentException("Ana parola en az 12 karakter olmalı.");
        }
        if (password.length > 256) {
            throw new IllegalArgumentException("Ana parola en fazla 256 karakter olabilir.");
        }
        if (containsControlOrNull(password)) {
            throw new IllegalArgumentException("Ana parola geçersiz kontrol karakteri içeremez.");
        }
        if (isAllWhitespace(password)) {
            throw new IllegalArgumentException("Ana parola yalnızca boşluk karakterlerinden oluşamaz.");
        }
    }

    private static boolean containsControlOrNull(char[] value) {
        for (char ch : value) {
            if (ch == '\0' || Character.isISOControl(ch)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isAllWhitespace(char[] value) {
        for (char ch : value) {
            if (!Character.isWhitespace(ch)) {
                return false;
            }
        }
        return true;
    }

    private static void restrict(Path path, boolean directory) throws IOException {
        if (isPosix(path)) {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(directory ? "rwx------" : "rw-------"));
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
