package com.aerogroup.mcpanel.aeroguard;

import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.*;
import org.bouncycastle.cert.X509v3CertificateBuilder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509ExtensionUtils;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.bouncycastle.util.IPAddress;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.security.auth.DestroyFailedException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.*;
import java.security.cert.CertificateEncodingException;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPublicKey;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

public final class TlsCertificateManager {
    private static final String ALIAS = "aeromc-remote";
    private static final long MAX_STORE_BYTES = 256 * 1024;
    private static final long MAX_PASSWORD_BYTES = 512;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Path directory;
    private final Path storeFile;
    private final Path passwordFile;
    private final Path certificateFile;

    public TlsCertificateManager(Path directory) {
        Objects.requireNonNull(directory, "TLS dizini boş olamaz.");
        this.directory = directory.toAbsolutePath().normalize();
        this.storeFile = this.directory.resolve("remote-tls.p12");
        this.passwordFile = this.directory.resolve("remote-tls.secret");
        this.certificateFile = this.directory.resolve("remote-tls.crt");
    }

    public synchronized Material loadOrCreate(Collection<String> requestedHosts) throws Exception {
        prepareDirectory();
        rejectSymlink(storeFile);
        rejectSymlink(passwordFile);
        rejectSymlink(certificateFile);

        LinkedHashSet<String> hosts = normalizeHosts(requestedHosts);
        boolean storeExists = Files.exists(storeFile, LinkOption.NOFOLLOW_LINKS);
        boolean passwordExists = Files.exists(passwordFile, LinkOption.NOFOLLOW_LINKS);

        if (storeExists != passwordExists) {
            throw new IOException("TLS kimlik dosyalarından biri eksik; kasa bütünlüğü bozulmuş.");
        }

        if (storeExists) {
            if (!Files.isRegularFile(storeFile, LinkOption.NOFOLLOW_LINKS) || !Files.isRegularFile(passwordFile, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("TLS kimlik dosyaları normal dosya değil.");
            }
            if (Files.size(storeFile) > MAX_STORE_BYTES || Files.size(passwordFile) > MAX_PASSWORD_BYTES) {
                throw new IOException("TLS kimlik dosyası güvenli boyut sınırını aştı.");
            }

            byte[] rawPassword = null;
            char[] password = null;
            try {
                rawPassword = readAllNoFollow(passwordFile, (int) MAX_PASSWORD_BYTES);
                password = decodeTrimmedAscii(rawPassword);
                if (password.length < 32 || password.length > 256) {
                    throw new IOException("TLS kasa parolası uzunluğu geçersiz.");
                }
                KeyStore store = loadStore(password);
                if (!store.isKeyEntry(ALIAS)) {
                    throw new IOException("TLS deposunda özel anahtar kaydı bulunamadı.");
                }
                if (!(store.getCertificate(ALIAS) instanceof X509Certificate certificate)) {
                    throw new IOException("TLS deposunda geçerli X.509 sertifikası bulunamadı.");
                }
                if (valid(certificate, hosts)) {
                    return material(store, password, certificate);
                }
            } finally {
                if (rawPassword != null) Arrays.fill(rawPassword, (byte) 0);
                if (password != null) Arrays.fill(password, '\0');
            }
        }

        return create(hosts);
    }

    public Path certificateFile() {
        return certificateFile;
    }

    private Material create(Set<String> hosts) throws Exception {
        prepareDirectory();
        rejectSymlink(storeFile);
        rejectSymlink(passwordFile);
        rejectSymlink(certificateFile);

        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(3072, RANDOM);
        KeyPair pair = generator.generateKeyPair();

        char[] password = null;
        byte[] passwordBytes = null;
        byte[] p12Bytes = null;
        WipeableByteArrayOutputStream encoded = new WipeableByteArrayOutputStream();
        try {
            Instant now = Instant.now();
            X500Name name = new X500Name("CN=AeroMC Local Remote,O=AeroMC");
            BigInteger serial = new BigInteger(160, RANDOM).setBit(159);
            X509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(
                    name,
                    serial,
                    Date.from(now.minus(Duration.ofDays(1))),
                    Date.from(now.plus(Duration.ofDays(825))),
                    name,
                    pair.getPublic()
            );

            builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(false));
            builder.addExtension(Extension.keyUsage, true, new KeyUsage(KeyUsage.digitalSignature | KeyUsage.keyEncipherment));
            builder.addExtension(Extension.extendedKeyUsage, false, new ExtendedKeyUsage(KeyPurposeId.id_kp_serverAuth));

            JcaX509ExtensionUtils extensions = new JcaX509ExtensionUtils();
            builder.addExtension(Extension.subjectKeyIdentifier, false, extensions.createSubjectKeyIdentifier(pair.getPublic()));
            builder.addExtension(Extension.authorityKeyIdentifier, false, extensions.createAuthorityKeyIdentifier(pair.getPublic()));

            List<GeneralName> names = new ArrayList<>();
            for (String host : hosts) {
                names.add(new GeneralName(IPAddress.isValid(host) ? GeneralName.iPAddress : GeneralName.dNSName, host));
            }
            builder.addExtension(Extension.subjectAlternativeName, false, new GeneralNames(names.toArray(GeneralName[]::new)));

            ContentSigner signer = new JcaContentSignerBuilder("SHA256withRSA").build(pair.getPrivate());
            X509Certificate certificate = new JcaX509CertificateConverter().getCertificate(builder.build(signer));
            certificate.checkValidity();
            certificate.verify(pair.getPublic());

            password = randomPassword();
            passwordBytes = encodeAscii(password);

            KeyStore store = KeyStore.getInstance("PKCS12");
            store.load(null, password);
            store.setKeyEntry(ALIAS, pair.getPrivate(), password, new java.security.cert.Certificate[]{certificate});
            store.store(encoded, password);
            p12Bytes = encoded.toByteArray();

            atomic(storeFile, p12Bytes);
            atomic(passwordFile, passwordBytes);
            String pem = "-----BEGIN CERTIFICATE-----\n"
                    + Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(certificate.getEncoded())
                    + "\n-----END CERTIFICATE-----\n";
            atomic(certificateFile, pem.getBytes(StandardCharsets.US_ASCII));

            restrict(storeFile, false);
            restrict(passwordFile, false);
            restrict(certificateFile, false);

            return material(store, password, certificate);
        } finally {
            encoded.wipe();
            if (p12Bytes != null) Arrays.fill(p12Bytes, (byte) 0);
            if (passwordBytes != null) Arrays.fill(passwordBytes, (byte) 0);
            if (password != null) Arrays.fill(password, '\0');
            destroyPrivateKey(pair.getPrivate());
        }
    }

    private KeyStore loadStore(char[] password) throws Exception {
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (InputStream input = Files.newInputStream(storeFile, LinkOption.NOFOLLOW_LINKS)) {
            store.load(input, password);
        }
        return store;
    }

    private Material material(KeyStore store, char[] password, X509Certificate certificate) throws Exception {
        KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(store, password);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(keys.getKeyManagers(), null, RANDOM);
        return new Material(context, certificate, fingerprint(certificate), certificateFile);
    }

    private boolean valid(X509Certificate certificate, Set<String> hosts) {
        try {
            certificate.checkValidity(Date.from(Instant.now().plus(Duration.ofDays(30))));
            certificate.verify(certificate.getPublicKey());
            if (!(certificate.getPublicKey() instanceof RSAPublicKey rsa)
                    || rsa.getModulus().bitLength() < 3072
                    || !certificate.getSigAlgName().toUpperCase(Locale.ROOT).contains("SHA256WITHRSA")) {
                return false;
            }
            if (certificate.getBasicConstraints() != -1) {
                return false;
            }
            boolean[] usage = certificate.getKeyUsage();
            if (usage == null || usage.length < 3 || !usage[0] || !usage[2]) {
                return false;
            }
            List<String> extended = certificate.getExtendedKeyUsage();
            if (extended == null || !extended.contains(KeyPurposeId.id_kp_serverAuth.getId())) {
                return false;
            }

            Set<String> covered = new HashSet<>();
            Collection<List<?>> values = certificate.getSubjectAlternativeNames();
            if (values != null) {
                for (List<?> value : values) {
                    if (value.size() >= 2 && value.get(0) instanceof Integer tag) {
                        String entry = Objects.toString(value.get(1), "").strip();
                        if (!entry.isEmpty()) {
                            covered.add(tag == GeneralName.iPAddress ? canonicalIp(entry) : entry.toLowerCase(Locale.ROOT));
                        }
                    }
                }
            }

            for (String host : hosts) {
                String expected = IPAddress.isValid(host) ? canonicalIp(host) : host.toLowerCase(Locale.ROOT);
                if (!covered.contains(expected)) {
                    return false;
                }
            }
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static LinkedHashSet<String> normalizeHosts(Collection<String> requestedHosts) {
        LinkedHashSet<String> hosts = new LinkedHashSet<>();
        hosts.add("localhost");
        hosts.add("127.0.0.1");
        if (requestedHosts == null) {
            return hosts;
        }
        for (String raw : requestedHosts) {
            if (raw == null) continue;
            String value = raw.strip();
            if (value.isEmpty()) continue;
            if (value.startsWith("[") && value.endsWith("]") && value.length() > 2) {
                value = value.substring(1, value.length() - 1);
            }
            int zoneIndex = value.indexOf('%');
            if (zoneIndex > 0) {
                value = value.substring(0, zoneIndex);
            }
            if (value.length() > 253 || containsControl(value)) {
                throw new IllegalArgumentException("Geçersiz TLS ana bilgisayar adı: " + value);
            }
            if (IPAddress.isValid(value)) {
                hosts.add(value);
            } else if (value.matches("[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?(?:\\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)*")) {
                hosts.add(value.toLowerCase(Locale.ROOT));
            } else {
                throw new IllegalArgumentException("Desteklenmeyen TLS ana bilgisayar biçimi: " + value);
            }
        }
        return hosts;
    }

    private static String canonicalIp(String ip) {
        if (!IPAddress.isValid(ip)) {
            return ip.toLowerCase(Locale.ROOT);
        }
        try {
            return InetAddress.getByName(ip).getHostAddress().toLowerCase(Locale.ROOT);
        } catch (UnknownHostException ignored) {
            return ip.toLowerCase(Locale.ROOT);
        }
    }

    private static boolean containsControl(String value) {
        return value.codePoints().anyMatch(cp -> Character.isISOControl(cp) || Character.getType(cp) == Character.FORMAT);
    }

    private static String fingerprint(X509Certificate certificate) throws CertificateEncodingException, NoSuchAlgorithmException {
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(certificate.getEncoded());
        StringJoiner value = new StringJoiner(":");
        for (byte item : hash) {
            value.add(String.format(Locale.ROOT, "%02X", item));
        }
        return value.toString();
    }

    private static char[] randomPassword() {
        byte[] random = new byte[32];
        byte[] encoded = null;
        try {
            RANDOM.nextBytes(random);
            encoded = Base64.getUrlEncoder().withoutPadding().encode(random);
            char[] chars = new char[encoded.length];
            for (int i = 0; i < encoded.length; i++) {
                chars[i] = (char) encoded[i];
            }
            return chars;
        } finally {
            Arrays.fill(random, (byte) 0);
            if (encoded != null) Arrays.fill(encoded, (byte) 0);
        }
    }

    private static byte[] encodeAscii(char[] chars) {
        ByteBuffer buffer = StandardCharsets.US_ASCII.encode(CharBuffer.wrap(chars));
        byte[] bytes = new byte[buffer.remaining()];
        buffer.get(bytes);
        if (buffer.hasArray()) {
            Arrays.fill(buffer.array(), (byte) 0);
        }
        return bytes;
    }

    private static char[] decodeTrimmedAscii(byte[] raw) throws IOException {
        int start = 0;
        int end = raw.length;
        while (start < end && (raw[start] == ' ' || raw[start] == '\t' || raw[start] == '\r' || raw[start] == '\n')) {
            start++;
        }
        while (end > start && (raw[end - 1] == ' ' || raw[end - 1] == '\t' || raw[end - 1] == '\r' || raw[end - 1] == '\n')) {
            end--;
        }
        for (int i = start; i < end; i++) {
            int b = raw[i] & 0xFF;
            if (b < 0x21 || b > 0x7E) {
                throw new IOException("TLS kasa parolası geçersiz karakter içeriyor.");
            }
        }
        CharBuffer buffer = StandardCharsets.US_ASCII.decode(ByteBuffer.wrap(raw, start, end - start));
        char[] chars = new char[buffer.remaining()];
        buffer.get(chars);
        if (buffer.hasArray()) {
            Arrays.fill(buffer.array(), '\0');
        }
        return chars;
    }

    private static byte[] readAllNoFollow(Path file, int maxBytes) throws IOException {
        try (InputStream input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] data = input.readNBytes(maxBytes + 1);
            if (data.length > maxBytes) {
                Arrays.fill(data, (byte) 0);
                throw new IOException("TLS kimlik dosyası güvenli boyut sınırını aştı.");
            }
            return data;
        }
    }

    private void prepareDirectory() throws IOException {
        if (Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(directory) || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("TLS klasörü geçersiz veya simgesel bağlantı.");
            }
        } else if (isPosix(directory)) {
            FileAttribute<Set<PosixFilePermission>> attr =
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"));
            Files.createDirectories(directory, attr);
        } else {
            Files.createDirectories(directory);
        }
        if (Files.isSymbolicLink(directory) || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("TLS klasörü güvenli biçimde doğrulanamadı.");
        }
        restrict(directory, true);
    }

    private static void rejectSymlink(Path file) throws IOException {
        if (Files.isSymbolicLink(file)) {
            throw new IOException("TLS kimlik dosyası simgesel bağlantı olamaz: " + file.getFileName());
        }
    }

    private static void atomic(Path file, byte[] bytes) throws IOException {
        if (Files.isSymbolicLink(file)) {
            throw new IOException("TLS kimlik dosyası simgesel bağlantı olamaz.");
        }
        Path parent = file.getParent();
        Path temporary = isPosix(parent)
                ? Files.createTempFile(parent, ".remote-tls-", ".tmp",
                        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
                : Files.createTempFile(parent, ".remote-tls-", ".tmp");
        try {
            Files.write(temporary, bytes);
            restrict(temporary, false);
            try {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
            restrict(file, false);
        } finally {
            Files.deleteIfExists(temporary);
        }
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

    private static void destroyPrivateKey(PrivateKey key) {
        if (key != null) {
            try {
                key.destroy();
            } catch (DestroyFailedException | UnsupportedOperationException ignored) { }
        }
    }

    private static final class WipeableByteArrayOutputStream extends ByteArrayOutputStream {
        void wipe() {
            Arrays.fill(buf, (byte) 0);
            reset();
        }
    }

    public record Material(SSLContext context, X509Certificate certificate, String fingerprint, Path certificateFile) {
        public Material {
            Objects.requireNonNull(context, "SSLContext boş olamaz.");
            Objects.requireNonNull(certificate, "Sertifika boş olamaz.");
            Objects.requireNonNull(fingerprint, "Sertifika parmak izi boş olamaz.");
            Objects.requireNonNull(certificateFile, "Sertifika dosya yolu boş olamaz.");
        }
    }
}
