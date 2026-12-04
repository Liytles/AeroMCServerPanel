package com.aerogroup.mcpanel.aeroguard;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.*;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

public final class SafePathGuard {
    private static final Set<String> WINDOWS_RESERVED_NAMES = Set.of(
            "CON", "PRN", "AUX", "NUL",
            "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
            "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9"
    );
    private static final Pattern DRIVE_PREFIX = Pattern.compile("^[a-zA-Z]:.*");

    private SafePathGuard() { }

    public static Path serverJar(Path jar) throws IOException {
        if (jar == null) throw new IOException("Sunucu JAR yolu boş.");
        validateRawPathString(jar.toString());

        Path absolute = jar.toAbsolutePath().normalize();
        if (Files.isSymbolicLink(absolute)) {
            throw new IOException("Güvenlik nedeniyle simgesel bağlantı olan sunucu JAR'ı kullanılamaz.");
        }
        if (!Files.isRegularFile(absolute, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Geçerli bir sunucu JAR dosyası bulunamadı.");
        }

        String fileName = absolute.getFileName() == null ? "" : absolute.getFileName().toString().toLowerCase(Locale.ROOT);
        if (!fileName.endsWith(".jar")) {
            throw new IOException("Seçilen dosya geçerli bir .jar uzantısına sahip değil.");
        }

        Path real = absolute.toRealPath(LinkOption.NOFOLLOW_LINKS);
        Path parent = real.getParent();
        if (parent == null || Files.isSymbolicLink(parent)) {
            throw new IOException("Sunucu JAR üst klasörü geçersiz veya simgesel bağlantı.");
        }
        return real;
    }

    public static Path requireWithin(Path root, Path target, boolean allowMissingLeaf) throws IOException {
        if (root == null || target == null) throw new IOException("Güvenli dosya kökü belirlenemedi.");
        validateRawPathString(root.toString());
        validateRawPathString(target.toString());

        Path absoluteRoot = root.toAbsolutePath().normalize();
        if (!Files.isDirectory(absoluteRoot, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(absoluteRoot)) {
            throw new IOException("Sunucu klasörü geçersiz veya simgesel bağlantı.");
        }

        Path rootReal = absoluteRoot.toRealPath(LinkOption.NOFOLLOW_LINKS);
        Path absoluteTarget = target.toAbsolutePath().normalize();

        if (absoluteTarget.equals(absoluteRoot) || absoluteTarget.equals(rootReal)) {
            throw new IOException("Sunucu kök dizininin kendisi üzerinde doğrudan işlem yapılamaz.");
        }
        if (!absoluteTarget.startsWith(absoluteRoot)) {
            throw new IOException("Sunucu klasörü dışındaki dosya işlemi engellendi.");
        }

        Path relative = absoluteRoot.relativize(absoluteTarget);
        Path cursor = rootReal;
        for (Path part : relative) {
            validateSegment(part.toString());
            cursor = cursor.resolve(part);
            if (Files.isSymbolicLink(cursor)) {
                throw new IOException("Simgesel bağlantı üzerinden dosya işlemi engellendi: " + part);
            }
            if (!Files.exists(cursor, LinkOption.NOFOLLOW_LINKS)) {
                break;
            }
        }

        Path existing = absoluteTarget;
        while (existing != null && !Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) {
            existing = existing.getParent();
        }
        if (existing == null) {
            throw new IOException("Dosyanın gerçek üst dizini doğrulanamadı.");
        }

        Path existingReal = existing.toRealPath(LinkOption.NOFOLLOW_LINKS);
        if (!existingReal.startsWith(rootReal)) {
            throw new IOException("Dosyanın gerçek yolu sunucu klasörü dışında.");
        }

        boolean leafExists = Files.exists(absoluteTarget, LinkOption.NOFOLLOW_LINKS);
        if (!allowMissingLeaf && !leafExists) {
            throw new NoSuchFileException(absoluteTarget.toString());
        }

        if (leafExists) {
            Path targetReal = absoluteTarget.toRealPath(LinkOption.NOFOLLOW_LINKS);
            if (targetReal.equals(rootReal) || !targetReal.startsWith(rootReal)) {
                throw new IOException("Hedef dosyanın gerçek yolu sunucu klasörü dışında.");
            }
            return targetReal;
        }

        Path remaining = existing.relativize(absoluteTarget);
        return existingReal.resolve(remaining).normalize();
    }

    public static Path resolve(Path root, String child, boolean allowMissingLeaf) throws IOException {
        if (child == null || child.isBlank()) {
            throw new IOException("Geçersiz göreli dosya yolu.");
        }
        validateRawPathString(child);

        String normalizedSlash = child.replace('\\', '/');
        if (normalizedSlash.startsWith("/") || DRIVE_PREFIX.matcher(child).matches()) {
            throw new IOException("Mutlak veya sürücü öneki içeren yol kullanılamaz.");
        }

        Path childPath;
        try {
            childPath = Path.of(child);
        } catch (InvalidPathException e) {
            throw new IOException("İşletim sistemi tarafından geçersiz sayılan dosya yolu: " + e.getReason(), e);
        }

        if (childPath.isAbsolute()) {
            throw new IOException("Geçersiz göreli dosya yolu.");
        }
        return requireWithin(root, root.resolve(childPath).normalize(), allowMissingLeaf);
    }

    public static InputStream openSecureInput(Path root, String child) throws IOException {
        Path safe = resolve(root, child, false);
        return Files.newInputStream(safe, LinkOption.NOFOLLOW_LINKS, StandardOpenOption.READ);
    }

    public static OutputStream openSecureOutput(Path root, String child, boolean truncate) throws IOException {
        Path safe = resolve(root, child, true);
        OpenOption[] options = truncate
                ? new OpenOption[]{LinkOption.NOFOLLOW_LINKS, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE}
                : new OpenOption[]{LinkOption.NOFOLLOW_LINKS, StandardOpenOption.CREATE, StandardOpenOption.APPEND, StandardOpenOption.WRITE};
        return Files.newOutputStream(safe, options);
    }

    private static void validateRawPathString(String raw) throws IOException {
        if (raw.indexOf('\0') >= 0) {
            throw new IOException("Dosya yolunda geçersiz null bayt tespit edildi.");
        }
    }

    private static void validateSegment(String segment) throws IOException {
        if (segment.isEmpty()) return;
        String baseName = segment.contains(".") ? segment.substring(0, segment.indexOf('.')) : segment;
        if (WINDOWS_RESERVED_NAMES.contains(baseName.toUpperCase(Locale.ROOT))) {
            throw new IOException("Rezerve işletim sistemi aygıt adı dosya yolu olarak kullanılamaz: " + segment);
        }
    }
}
