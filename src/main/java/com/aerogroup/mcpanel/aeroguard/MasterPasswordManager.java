package com.aerogroup.mcpanel.aeroguard;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.*;

public final class MasterPasswordManager {
    private static final Path DATA = Path.of(System.getProperty("user.home"), ".aeromc-panel").toAbsolutePath().normalize();
    private static final Path FILE = DATA.resolve("master-password.properties");
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int ITERATIONS = 600_000;
    private static final int MIN_ITERATIONS = 100_000;
    private static final int MAX_ITERATIONS = 1_000_000;
    private static final long MAX_FILE_BYTES = 8192L;
    private static final byte[] AAD = "AeroMC/master-password/v1".getBytes(StandardCharsets.UTF_8);

    private MasterPasswordManager() { }

    public static Path dataDirectory() {
        return DATA;
    }

    public static boolean isConfigured() {
        return !Files.isSymbolicLink(DATA)
                && Files.isDirectory(DATA, LinkOption.NOFOLLOW_LINKS)
                && !Files.isSymbolicLink(FILE)
                && Files.isRegularFile(FILE, LinkOption.NOFOLLOW_LINKS);
    }

    public static synchronized void create(char[] password) throws Exception {
        if (isConfigured()) {
            throw new IllegalStateException("Ana parola zaten oluşturulmuş; mevcut parolanın üzerine doğrudan yazılamaz.");
        }
        validate(password);
        prepareDirectory();
        writeVerifier(password);
    }

    public static synchronized void change(char[] currentPassword, char[] newPassword) throws Exception {
        if (!isConfigured()) {
            throw new IllegalStateException("Henüz yapılandırılmış bir ana parola bulunmuyor.");
        }
        if (!verify(currentPassword)) {
            throw new SecurityException("Mevcut ana parola doğrulanamadı.");
        }
        validate(newPassword);
        prepareDirectory();
        writeVerifier(newPassword);
    }

    private static void writeVerifier(char[] password) throws Exception {
        byte[] salt = random(16);
        byte[] derived = null;
        byte[] verifier = null;
        Properties properties = new Properties();
        try {
            derived = derive(password, salt, ITERATIONS);
            verifier = digest(derived);
            properties.setProperty("version", "1");
            properties.setProperty("iterations", Integer.toString(ITERATIONS));
            properties.setProperty("salt", Base64.getEncoder().encodeToString(salt));
            properties.setProperty("verifier", Base64.getEncoder().encodeToString(verifier));
            write(FILE, properties);
        } finally {
            properties.clear();
            wipe(salt);
            wipe(derived);
            wipe(verifier);
        }
    }

    public static boolean verify(char[] password) throws Exception {
        if (password == null || password.length < 12 || password.length > 256 || containsControlOrNull(password)) {
            return false;
        }
        if (!isConfigured()) {
            return false;
        }
        requireSafeDirectory(DATA);
        if (Files.isSymbolicLink(FILE) || !Files.isRegularFile(FILE, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Ana parola doğrulama dosyası geçersiz veya simgesel bağlantı.");
        }
        if (Files.size(FILE) > MAX_FILE_BYTES) {
            throw new IOException("Ana parola doğrulama dosyası güvenli boyut sınırını aştı.");
        }

        Properties values = new Properties();
        try (var stream = Files.newInputStream(FILE, LinkOption.NOFOLLOW_LINKS);
             var reader = new InputStreamReader(stream, StandardCharsets.UTF_8)) {
            values.load(reader);
        }

        if (!"1".equals(required(values, "version").trim())) {
            throw new IOException("Ana parola doğrulama sürümü desteklenmiyor.");
        }

        int iterations;
        try {
            iterations = Integer.parseInt(required(values, "iterations").trim());
        } catch (NumberFormatException error) {
            throw new IOException("Ana parola iterasyon bilgisi bozuk.", error);
        }
        if (iterations < MIN_ITERATIONS || iterations > MAX_ITERATIONS) {
            throw new IOException("Ana parola doğrulama parametreleri geçersiz.");
        }

        byte[] salt;
        byte[] expected;
        try {
            salt = Base64.getDecoder().decode(required(values, "salt").trim());
            expected = Base64.getDecoder().decode(required(values, "verifier").trim());
        } catch (IllegalArgumentException error) {
            throw new IOException("Ana parola doğrulama kodlaması bozuk.", error);
        } finally {
            values.clear();
        }

        byte[] derived = null;
        byte[] actual = null;
        try {
            if (salt.length != 16 || expected.length != 32) {
                throw new IOException("Ana parola doğrulama dosyası bozuk.");
            }
            derived = derive(password, salt, iterations);
            actual = digest(derived);
            return MessageDigest.isEqual(expected, actual);
        } finally {
            wipe(salt);
            wipe(expected);
            wipe(derived);
            wipe(actual);
        }
    }

    private static byte[] derive(char[] password, byte[] salt, int iterations) throws Exception {
        PBEKeySpec spec = new PBEKeySpec(password, salt, iterations, 256);
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        } finally {
            spec.clearPassword();
        }
    }

    private static byte[] digest(byte[] value) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        digest.update(AAD);
        return digest.digest(value);
    }

    private static String required(Properties values, String key) throws IOException {
        String value = values.getProperty(key);
        if (value == null || value.isBlank()) {
            throw new IOException("Ana parola doğrulama dosyası bozuk.");
        }
        return value;
    }

    private static void validate(char[] password) {
        if (password == null || password.length < 12) {
            throw new IllegalArgumentException("AeroMC ana parolası en az 12 karakter olmalı.");
        }
        if (password.length > 256) {
            throw new IllegalArgumentException("AeroMC ana parolası en fazla 256 karakter olabilir.");
        }
        if (containsControlOrNull(password)) {
            throw new IllegalArgumentException("AeroMC ana parolası geçersiz kontrol karakteri içeremez.");
        }
        if (isAllWhitespace(password)) {
            throw new IllegalArgumentException("AeroMC ana parolası yalnızca boşluk karakterlerinden oluşamaz.");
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

    private static byte[] random(int size) {
        byte[] value = new byte[size];
        RANDOM.nextBytes(value);
        return value;
    }

    private static void prepareDirectory() throws IOException {
        if (Files.exists(DATA, LinkOption.NOFOLLOW_LINKS)) {
            requireSafeDirectory(DATA);
        } else if (isPosix(DATA.getRoot() != null ? DATA.getRoot() : Path.of("."))) {
            FileAttribute<Set<PosixFilePermission>> attr =
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"));
            Files.createDirectories(DATA, attr);
        } else {
            Files.createDirectories(DATA);
        }
        requireSafeDirectory(DATA);
        restrict(DATA, true);
    }

    private static void requireSafeDirectory(Path directory) throws IOException {
        if (directory == null || Files.isSymbolicLink(directory) || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("AeroMC veri klasörü güvenli değil.");
        }
    }

    private static void write(Path file, Properties properties) throws IOException {
        if (Files.isSymbolicLink(file)) {
            throw new IOException("Ana parola dosyası simgesel bağlantı olamaz.");
        }
        Path temporary = createSecureTempFile(DATA);
        try {
            try (Writer writer = Files.newBufferedWriter(temporary, StandardCharsets.UTF_8)) {
                properties.store(writer, "AeroMC master password verifier");
            }
            restrict(temporary, false);
            try {
                Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
            restrict(file, false);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static Path createSecureTempFile(Path parent) throws IOException {
        if (isPosix(parent)) {
            FileAttribute<Set<PosixFilePermission>> attr =
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"));
            return Files.createTempFile(parent, ".aeromc-master-", ".tmp", attr);
        }
        return Files.createTempFile(parent, ".aeromc-master-", ".tmp");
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

    private static void wipe(byte[] value) {
        if (value != null) {
            Arrays.fill(value, (byte) 0);
        }
    }
}
