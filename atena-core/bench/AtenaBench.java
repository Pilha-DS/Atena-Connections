import org.bouncycastle.crypto.digests.SHA256Digest;
import org.bouncycastle.crypto.engines.AESEngine;
import org.bouncycastle.crypto.generators.Argon2BytesGenerator;
import org.bouncycastle.crypto.hpke.HPKE;
import org.bouncycastle.crypto.hpke.HPKEContextWithEncapsulation;
import org.bouncycastle.crypto.modes.GCMBlockCipher;
import org.bouncycastle.crypto.params.AEADParameters;
import org.bouncycastle.crypto.params.Argon2Parameters;
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters;
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters;
import org.bouncycastle.crypto.params.KeyParameter;
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters;
import org.bouncycastle.crypto.params.X25519PublicKeyParameters;
import org.bouncycastle.crypto.signers.Ed25519Signer;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Comparative benchmark harness for Atena Connections.
 *
 * "before" mirrors the Kotlin/JVM implementation currently in production:
 * MessageDigest + java.nio streams, BouncyCastle AES-GCM/HPKE/Ed25519/Argon2id,
 * java.util.zip GZIP and the in-memory blob upload path.
 *
 * "after" calls Rust through direct JNI (NativeBridge in this class) with
 * coarse-grained operations. All sizes, files and conditions are shared.
 */
public class AtenaBench {

    static {
        System.loadLibrary("atena_bench_jni");
    }

    // Native Rust entry points (atena-jni-bench).
    static native String nativeSha256File(String path);
    static native String nativeCopyHashWrite(String src, String dst, boolean sync);
    static native boolean nativeVerifyFile(String path, String expected);
    static native long nativeBlobBegin(String path, long maxBytes);
    static native boolean nativeBlobWriteArray(long handle, byte[] data, int offset, int length);
    static native boolean nativeBlobWriteBuffer(long handle, ByteBuffer buffer, int length);
    static native String nativeBlobFinish(long handle, boolean sync);
    static native void nativeBlobAbort(long handle);
    static native long nativeHashInit();
    static native boolean nativeHashUpdateArray(long handle, byte[] data, int offset, int length);
    static native boolean nativeHashUpdateBuffer(long handle, ByteBuffer buffer, int length);
    static native String nativeHashFinish(long handle);
    static native String nativeBuildManifest(String path, long blockSize);
    static native boolean nativeVerifyManifest(String path, String manifestJson);
    static native byte[] nativeReadBlock(String path, String manifestJson, int index);
    static native boolean nativeWriteBlock(String path, String manifestJson, int index, byte[] data);
    static native boolean nativeWriteBlockFromFile(String payload, String manifestJson, int index, String blockPath, boolean sync);
    static native boolean nativeVerifyReconstructed(String path, String manifestJson);
    static native byte[] nativeAesSeal(byte[] key, byte[] nonce, byte[] plaintext, byte[] aad);
    static native byte[] nativeAesOpen(byte[] key, byte[] nonce, byte[] ciphertext, byte[] aad);
    static native byte[] nativeGzipCompress(byte[] data, int level);
    static native byte[] nativeGzipDecompress(byte[] data, long maxOutput);
    static native boolean nativeGzipCompressFile(String src, String dst, int level);
    static native boolean nativeGzipDecompressFile(String src, String dst, long maxOutput);
    static native byte[] nativeEd25519Sign(byte[] seed, byte[] message);
    static native boolean nativeEd25519Verify(byte[] publicKey, byte[] message, byte[] signature);
    static native byte[] nativeHpkeSealBase(byte[] recipientPublic, byte[] info, byte[] aad, byte[] plaintext);
    static native byte[] nativeArgon2id(byte[] passphrase, byte[] salt, byte[] secret, int memoryKb, int iterations, int parallelism, int length);
    static native int nativeNoop(int value);
    static native String nativeLastError();

    static final int FFI_CHUNK_DEFAULT = 256 * 1024;
    static final long ENTRY_BLOCK = 1024 * 1024;

    static String platform;
    static Path workDir;
    static Path blobsDir;
    static int runs = 10;
    static int warmupRuns = 2;
    static String outPath;
    static long ffiCallsThisOp = 0;
    static final Map<Long, Path> sourceCache = new HashMap<Long, Path>();
    static final Map<Long, Path> randomCache = new HashMap<Long, Path>();
    static final Map<Long, Path> textCache = new HashMap<Long, Path>();
    static Object threadBean = null;
    static java.lang.reflect.Method threadCpuTimeMethod = null;
    static {
        try {
            Class<?> factory = Class.forName("java.lang.management.ManagementFactory");
            Object bean = factory.getMethod("getThreadMXBean").invoke(null);
            java.lang.reflect.Method supported = bean.getClass().getMethod("isCurrentThreadCpuTimeSupported");
            java.lang.reflect.Method time = bean.getClass().getMethod("getCurrentThreadCpuTime");
            if (Boolean.TRUE.equals(supported.invoke(bean))) {
                threadBean = bean;
                threadCpuTimeMethod = time;
            }
        } catch (Throwable ignored) {
        }
    }

    interface Op {
        void prepare() throws Exception;
        void run() throws Exception;
    }

    public static void main(String[] args) throws Exception {
        platform = arg(args, "--platform", "linux");
        workDir = Paths.get(arg(args, "--dir", "atena-bench-work"));
        outPath = arg(args, "--out", "atena-bench.csv");
        runs = Integer.parseInt(arg(args, "--runs", "10"));
        warmupRuns = Integer.parseInt(arg(args, "--warmup", "2"));
        String scenarioArg = arg(args, "--scenarios", "");
        String sizeArg = arg(args, "--sizes", "1024,102400,1048576,10485760,104857600,1073741824");
        List<String> scenarios = new ArrayList<String>();
        if (scenarioArg.isEmpty()) {
            scenarios.add("all");
        } else {
            for (String part : scenarioArg.split(",")) {
                if (!part.trim().isEmpty()) scenarios.add(part.trim());
            }
        }
        blobsDir = workDir.resolve("blobs");
        Files.createDirectories(blobsDir);

        List<Long> sizes = new ArrayList<Long>();
        for (String part : sizeArg.split(",")) {
            sizes.add(parseSize(part.trim()));
        }

        File out = new File(outPath);
        if (out.getParentFile() != null) out.getParentFile().mkdirs();
        FileOutputStream journal = new FileOutputStream(out, true);
        try {
            for (Long size : sizes) {
                for (String scenario : scenarios) {
                    if (!applies(scenario, size)) continue;
                    runScenario(scenario, size, journal);
                }
            }
        } finally {
            journal.close();
        }
    }

    static String arg(String[] args, String name, String fallback) {
        for (int i = 0; i < args.length - 1; i++) {
            if (args[i].equals(name)) return args[i + 1];
        }
        return fallback;
    }

    static long parseSize(String value) {
        if (value.equalsIgnoreCase("argon2")) return 0L;
        String lower = value.toLowerCase();
        if (lower.endsWith("kib")) return Long.parseLong(lower.substring(0, lower.length() - 3)) * 1024L;
        if (lower.endsWith("mib")) return Long.parseLong(lower.substring(0, lower.length() - 3)) * 1024L * 1024L;
        if (lower.endsWith("gib")) return Long.parseLong(lower.substring(0, lower.length() - 3)) * 1024L * 1024L * 1024L;
        if (lower.endsWith("kb")) return Long.parseLong(lower.substring(0, lower.length() - 2)) * 1024L;
        if (lower.endsWith("mb")) return Long.parseLong(lower.substring(0, lower.length() - 2)) * 1024L * 1024L;
        if (lower.endsWith("gb")) return Long.parseLong(lower.substring(0, lower.length() - 2)) * 1024L * 1024L * 1024L;
        return Long.parseLong(lower);
    }

    static boolean applies(String scenario, long size) {
        if (scenario.equals("all")) return false;
        if (scenario.equals("ed25519_sign") || scenario.equals("ed25519_verify")) {
            return size <= 10L * 1024 * 1024 || size == 0;
        }
        if (scenario.equals("hpke_seal")) {
            return size <= 10L * 1024 * 1024 || size == 0;
        }
        if (scenario.equals("aes_seal") || scenario.equals("aes_open")) {
            return size <= 100L * 1024 * 1024 || size == 0;
        }
        if (scenario.startsWith("gzip_")) {
            return size > 0 && size <= 100L * 1024 * 1024;
        }
        if (scenario.equals("upload_memory")) {
            return size > 0 && size <= 100L * 1024 * 1024;
        }
        if (scenario.equals("argon2id")) {
            return size == 0;
        }
        if (scenario.equals("ffi_overhead")) {
            return size == 0;
        }
        return size > 0;
    }

    // ------------------------------------------------------------------
    // Measurement plumbing
    // ------------------------------------------------------------------

    static long cpuNowNs() {
        try {
            if (threadBean != null && threadCpuTimeMethod != null) {
                long value = ((Long) threadCpuTimeMethod.invoke(threadBean)).longValue();
                if (value >= 0) return value;
            }
        } catch (Throwable ignored) {
        }
        return processCpuNs();
    }

    static long processCpuNs() {
        try {
            String stat = new String(Files.readAllBytes(Paths.get("/proc/self/stat")), StandardCharsets.US_ASCII);
            int close = stat.lastIndexOf(')');
            String[] fields = stat.substring(close + 2).split(" ");
            long utime = Long.parseLong(fields[11]);
            long stime = Long.parseLong(fields[12]);
            return (utime + stime) * 10_000_000L;
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    static void resetPeakRss() {
        try {
            Files.write(Paths.get("/proc/self/clear_refs"), "5\n".getBytes(StandardCharsets.US_ASCII));
        } catch (Throwable ignored) {
        }
    }

    static long parseStatusKb(String key) {
        try {
            for (String line : Files.readAllLines(Paths.get("/proc/self/status"), StandardCharsets.US_ASCII)) {
                if (line.startsWith(key + ":")) {
                    String rest = line.substring(key.length() + 1).trim();
                    String[] parts = rest.split("\\s+");
                    return Long.parseLong(parts[0]);
                }
            }
        } catch (Throwable ignored) {
        }
        return 0L;
    }

    static long rssKb() {
        return parseStatusKb("VmRSS");
    }

    static long peakRssKb() {
        return parseStatusKb("VmHWM");
    }

    static void record(FileOutputStream journal, String scenario, long size, String impl, int run,
                       long elapsedNs, long cpuNs, long peakKb, long rssBeforeKb, long ffiCalls,
                       boolean verified) throws Exception {
        double mib = size > 0 ? (size / (1024.0 * 1024.0)) : 0.0;
        double mbPerSec = elapsedNs > 0 ? mib / (elapsedNs / 1_000_000_000.0) : 0.0;
        String line = String.format(java.util.Locale.US,
                "%s,%s,%d,%s,%d,%d,%d,%d,%d,%d,%.3f,%d%n",
                platform, scenario, size, impl, run, elapsedNs, cpuNs, peakKb, rssBeforeKb,
                ffiCalls, mbPerSec, verified ? 1 : 0);
        journal.write(line.getBytes(StandardCharsets.UTF_8));
        journal.flush();
    }

    static void measureRun(FileOutputStream journal, String scenario, long size, String impl, int run,
                           Op op, boolean verified) throws Exception {
        op.prepare();
        long rssBefore = rssKb();
        resetPeakRss();
        ffiCallsThisOp = 0;
        long cpu0 = cpuNowNs();
        long t0 = System.nanoTime();
        op.run();
        long t1 = System.nanoTime();
        long cpu1 = cpuNowNs();
        long peak = peakRssKb();
        if (peak < rssBefore) peak = rssBefore;
        record(journal, scenario, size, impl, run, t1 - t0, Math.max(0, cpu1 - cpu0), peak, rssBefore,
                ffiCallsThisOp, verified);
    }

    static void runPair(FileOutputStream journal, String scenario, long size, Op before, Op after,
                        boolean verified) throws Exception {
        // Warmup (excluded from the recorded runs).
        for (int i = 0; i < warmupRuns; i++) {
            before.prepare();
            before.run();
            after.prepare();
            after.run();
        }
        // Alternated order reduces cache/thermal/order bias.
        for (int run = 1; run <= runs; run++) {
            if ((run & 1) == 1) {
                measureRun(journal, scenario, size, "before", run, before, verified);
                measureRun(journal, scenario, size, "after", run, after, verified);
            } else {
                measureRun(journal, scenario, size, "after", run, after, verified);
                measureRun(journal, scenario, size, "before", run, before, verified);
            }
        }
        System.out.println("done " + scenario + " " + size);
    }

    // ------------------------------------------------------------------
    // Fixtures
    // ------------------------------------------------------------------

    static Path fixture(long size, String kind) throws Exception {
        Path dir = workDir.resolve("fixtures");
        Files.createDirectories(dir);
        Path path = dir.resolve(kind + "-" + size + ".bin");
        if (Files.exists(path) && Files.size(path) == size) return path;
        Path tmp = dir.resolve(kind + "-" + size + ".tmp");
        try (OutputStream out = new BufferedOutputStream(new FileOutputStream(tmp.toFile()), 256 * 1024)) {
            byte[] buffer = new byte[256 * 1024];
            long written = 0;
            if (kind.equals("text")) {
                byte[] pattern = "Atena Connections syncs text and repeating blocks with Rust and Kotlin.\n00000000\n"
                        .getBytes(StandardCharsets.UTF_8);
                int pos = 0;
                while (written < size) {
                    int chunk = (int) Math.min(buffer.length, size - written);
                    for (int i = 0; i < chunk; i++) {
                        buffer[i] = pattern[pos % pattern.length];
                        pos++;
                    }
                    out.write(buffer, 0, chunk);
                    written += chunk;
                }
            } else if (kind.equals("random")) {
                long state = 0x9E3779B97F4A7C15L;
                while (written < size) {
                    int chunk = (int) Math.min(buffer.length, size - written);
                    for (int i = 0; i < chunk; i++) {
                        state ^= state << 13;
                        state ^= state >>> 7;
                        state ^= state << 17;
                        buffer[i] = (byte) state;
                    }
                    out.write(buffer, 0, chunk);
                    written += chunk;
                }
            } else {
                // Deterministic mixed pattern for general file scenarios.
                long state = 0x123456789ABCDEFL;
                byte[] pattern = "atena-connections-file-processing-benchmark\n".getBytes(StandardCharsets.UTF_8);
                int pos = 0;
                while (written < size) {
                    int chunk = (int) Math.min(buffer.length, size - written);
                    for (int i = 0; i < chunk; i++) {
                        if ((i & 7) == 0) {
                            state ^= state << 13;
                            state ^= state >>> 7;
                            state ^= state << 17;
                        }
                        buffer[i] = (byte) (pattern[pos % pattern.length] ^ (state & 3));
                        pos++;
                    }
                    out.write(buffer, 0, chunk);
                    written += chunk;
                }
            }
        }
        Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
        return path;
    }

    static Path source(long size) throws Exception {
        Path cached = sourceCache.get(size);
        if (cached == null) {
            cached = fixture(size, "mixed");
            sourceCache.put(size, cached);
        }
        return cached;
    }

    static Path randomFixture(long size) throws Exception {
        Path cached = randomCache.get(size);
        if (cached == null) {
            cached = fixture(size, "random");
            randomCache.put(size, cached);
        }
        return cached;
    }

    static Path textFixture(long size) throws Exception {
        Path cached = textCache.get(size);
        if (cached == null) {
            cached = fixture(size, "text");
            textCache.put(size, cached);
        }
        return cached;
    }

    // ------------------------------------------------------------------
    // Baseline Kotlin/JVM helpers
    // ------------------------------------------------------------------

    static String hex(byte[] bytes) {
        char[] out = new char[bytes.length * 2];
        char[] digits = "0123456789abcdef".toCharArray();
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xff;
            out[i * 2] = digits[v >>> 4];
            out[i * 2 + 1] = digits[v & 0x0f];
        }
        return new String(out);
    }

    static String baselineSha256File(Path path) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] buffer = new byte[64 * 1024];
        try (InputStream in = new FileInputStream(path.toFile())) {
            int read;
            while ((read = in.read(buffer)) > 0) {
                digest.update(buffer, 0, read);
            }
        }
        return hex(digest.digest());
    }

    static String baselineCopyHashWrite(Path src, Path dst) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] buffer = new byte[64 * 1024];
        try (InputStream in = new FileInputStream(src.toFile());
             OutputStream out = new BufferedOutputStream(new FileOutputStream(dst.toFile()), 64 * 1024)) {
            int read;
            while ((read = in.read(buffer)) > 0) {
                digest.update(buffer, 0, read);
                out.write(buffer, 0, read);
            }
            out.flush();
        }
        return hex(digest.digest());
    }

    static String baselineBlobStoreStream(Path src, Path targetDir) throws Exception {
        Path tmp = Files.createTempFile(targetDir, "blob-", ".part");
        Path target = null;
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[64 * 1024];
            try (InputStream in = new FileInputStream(src.toFile());
                 OutputStream out = new BufferedOutputStream(Files.newOutputStream(tmp), 64 * 1024)) {
                int read;
                while ((read = in.read(buffer)) > 0) {
                    digest.update(buffer, 0, read);
                    out.write(buffer, 0, read);
                }
                out.flush();
            }
            String hash = hex(digest.digest());
            target = targetDir.resolve(hash);
            if (!Files.exists(target)) {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } else {
                Files.deleteIfExists(tmp);
            }
            return hash;
        } catch (Throwable error) {
            runCatchingDelete(tmp);
            throw error;
        }
    }

    static String baselineBlobStoreMemory(Path src, Path targetDir) throws Exception {
        byte[] bytes = Files.readAllBytes(src);
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        String hash = hex(digest.digest(bytes));
        Path target = targetDir.resolve(hash);
        if (!Files.exists(target)) {
            Path tmp = Files.createTempFile(targetDir, "blob-", ".part");
            Files.write(tmp, bytes);
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        }
        return hash;
    }

    static void runCatchingDelete(Path path) {
        try {
            if (path != null) Files.deleteIfExists(path);
        } catch (Throwable ignored) {
        }
    }

    static byte[] baselineAesSeal(byte[] key, byte[] nonce, byte[] plaintext, byte[] aad) throws Exception {
        GCMBlockCipher cipher = new GCMBlockCipher(AESEngine.newInstance());
        cipher.init(true, new AEADParameters(new KeyParameter(key), 128, nonce, aad));
        byte[] out = new byte[cipher.getOutputSize(plaintext.length)];
        int len = cipher.processBytes(plaintext, 0, plaintext.length, out, 0);
        len += cipher.doFinal(out, len);
        return len == out.length ? out : Arrays.copyOf(out, len);
    }

    static byte[] baselineAesOpen(byte[] key, byte[] nonce, byte[] ciphertext, byte[] aad) throws Exception {
        GCMBlockCipher cipher = new GCMBlockCipher(AESEngine.newInstance());
        cipher.init(false, new AEADParameters(new KeyParameter(key), 128, nonce, aad));
        byte[] out = new byte[cipher.getOutputSize(ciphertext.length)];
        int len = cipher.processBytes(ciphertext, 0, ciphertext.length, out, 0);
        len += cipher.doFinal(out, len);
        return len == out.length ? out : Arrays.copyOf(out, len);
    }

    static byte[] baselineEd25519Sign(byte[] seed, byte[] message) {
        org.bouncycastle.crypto.signers.Ed25519Signer signer = new Ed25519Signer();
        signer.init(true, new Ed25519PrivateKeyParameters(seed, 0));
        signer.update(message, 0, message.length);
        return signer.generateSignature();
    }

    static boolean baselineEd25519Verify(byte[] publicKey, byte[] message, byte[] signature) {
        try {
            Ed25519Signer verifier = new Ed25519Signer();
            verifier.init(false, new Ed25519PublicKeyParameters(publicKey, 0));
            verifier.update(message, 0, message.length);
            return verifier.verifySignature(signature);
        } catch (Throwable ignored) {
            return false;
        }
    }

    static byte[] baselineHpkeOpen(byte[] recipientPrivate, byte[] packed, byte[] info, byte[] aad) throws Exception {
        int encLen = ((packed[0] & 0xff) << 24) | ((packed[1] & 0xff) << 16)
                | ((packed[2] & 0xff) << 8) | (packed[3] & 0xff);
        byte[] encapsulation = Arrays.copyOfRange(packed, 4, 4 + encLen);
        byte[] ciphertext = Arrays.copyOfRange(packed, 4 + encLen, packed.length);
        HPKE hpke = new HPKE(HPKE.mode_base, HPKE.kem_X25519_SHA256, HPKE.kdf_HKDF_SHA256, HPKE.aead_AES_GCM256);
        X25519PrivateKeyParameters priv = new X25519PrivateKeyParameters(recipientPrivate, 0);
        X25519PublicKeyParameters pub = priv.generatePublicKey();
        org.bouncycastle.crypto.AsymmetricCipherKeyPair keyPair =
                new org.bouncycastle.crypto.AsymmetricCipherKeyPair(pub, priv);
        return hpke.setupBaseR(encapsulation, keyPair, info).open(aad, ciphertext);
    }

    static byte[] baselineHpkeSeal(byte[] recipientPublic, byte[] info, byte[] aad, byte[] plaintext) throws Exception {
        HPKE hpke = new HPKE(HPKE.mode_base, HPKE.kem_X25519_SHA256, HPKE.kdf_HKDF_SHA256, HPKE.aead_AES_GCM256);
        X25519PublicKeyParameters pub = new X25519PublicKeyParameters(recipientPublic, 0);
        HPKEContextWithEncapsulation ctx = hpke.setupBaseS(pub, info);
        byte[] encapsulation = ctx.getEncapsulation();
        byte[] ciphertext = ctx.seal(aad, plaintext);
        byte[] out = new byte[4 + encapsulation.length + ciphertext.length];
        out[0] = (byte) (encapsulation.length >>> 24);
        out[1] = (byte) (encapsulation.length >>> 16);
        out[2] = (byte) (encapsulation.length >>> 8);
        out[3] = (byte) encapsulation.length;
        System.arraycopy(encapsulation, 0, out, 4, encapsulation.length);
        System.arraycopy(ciphertext, 0, out, 4 + encapsulation.length, ciphertext.length);
        return out;
    }

    static byte[] baselineArgon2(byte[] passphrase, byte[] salt, byte[] secret, int memoryKb,
                                 int iterations, int parallelism, int length) {
        Argon2Parameters params = new Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
                .withVersion(Argon2Parameters.ARGON2_VERSION_13)
                .withSalt(salt)
                .withSecret(secret)
                .withMemoryAsKB(memoryKb)
                .withIterations(iterations)
                .withParallelism(parallelism)
                .build();
        Argon2BytesGenerator generator = new Argon2BytesGenerator();
        generator.init(params);
        byte[] out = new byte[length];
        generator.generateBytes(passphrase, out);
        return out;
    }

    static void baselineGzipCompressFile(Path src, Path dst) throws Exception {
        byte[] buffer = new byte[64 * 1024];
        try (InputStream in = new FileInputStream(src.toFile());
             OutputStream fileOut = new BufferedOutputStream(new FileOutputStream(dst.toFile()), 64 * 1024);
             GZIPOutputStream gzip = new GZIPOutputStream(fileOut)) {
            int read;
            while ((read = in.read(buffer)) > 0) {
                gzip.write(buffer, 0, read);
            }
        }
    }

    static void baselineGzipDecompressFile(Path src, Path dst) throws Exception {
        byte[] buffer = new byte[64 * 1024];
        try (InputStream fileIn = new BufferedInputStream(new FileInputStream(src.toFile()), 64 * 1024);
             GZIPInputStream gzip = new GZIPInputStream(fileIn);
             OutputStream out = new BufferedOutputStream(new FileOutputStream(dst.toFile()), 64 * 1024)) {
            int read;
            while ((read = gzip.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
        }
    }

    static final class BaselineManifest {
        String fileHash;
        long size;
        long blockSize;
        List<String> blockHashes = new ArrayList<String>();
    }

    static BaselineManifest baselineBuildManifest(Path path, long blockSize) throws Exception {
        BaselineManifest manifest = new BaselineManifest();
        manifest.size = Files.size(path);
        manifest.blockSize = blockSize;
        MessageDigest full = MessageDigest.getInstance("SHA-256");
        MessageDigest blockDigest = MessageDigest.getInstance("SHA-256");
        byte[] buffer = new byte[64 * 1024];
        long inBlock = 0;
        try (InputStream in = new FileInputStream(path.toFile())) {
            int read;
            while ((read = in.read(buffer)) > 0) {
                int offset = 0;
                while (offset < read) {
                    int take = (int) Math.min(blockSize - inBlock, read - offset);
                    full.update(buffer, offset, take);
                    blockDigest.update(buffer, offset, take);
                    inBlock += take;
                    offset += take;
                    if (inBlock == blockSize) {
                        manifest.blockHashes.add(hex(blockDigest.digest()));
                        inBlock = 0;
                    }
                }
            }
        }
        if (inBlock > 0) {
            manifest.blockHashes.add(hex(blockDigest.digest()));
        }
        manifest.fileHash = hex(full.digest());
        return manifest;
    }

    // ------------------------------------------------------------------
    // Scenarios
    // ------------------------------------------------------------------

    static void runScenario(String scenario, long size, FileOutputStream journal) throws Exception {
        if (scenario.equals("argon2id")) {
            scenarioArgon2(journal);
        } else if (scenario.equals("ffi_overhead")) {
            scenarioFfiOverhead(journal);
        } else if (scenario.equals("sha256")) {
            scenarioSha256(size, journal);
        } else if (scenario.equals("copy_hash_write")) {
            scenarioCopyHashWrite(size, journal);
        } else if (scenario.equals("verify")) {
            scenarioVerify(size, journal);
        } else if (scenario.equals("manifest_build")) {
            scenarioManifestBuild(size, journal);
        } else if (scenario.equals("manifest_verify")) {
            scenarioManifestVerify(size, journal);
        } else if (scenario.equals("blob_store_stream")) {
            scenarioBlobStoreStream(size, journal);
        } else if (scenario.equals("blob_store_direct")) {
            scenarioBlobStoreDirect(size, journal);
        } else if (scenario.equals("upload_memory")) {
            scenarioUploadMemory(size, journal);
        } else if (scenario.equals("hash_ffi_64k_array")) {
            scenarioHashFfi(size, journal, 64 * 1024, false);
        } else if (scenario.equals("hash_ffi_256k_direct")) {
            scenarioHashFfi(size, journal, 256 * 1024, true);
        } else if (scenario.equals("aes_seal")) {
            scenarioAes(size, journal, true);
        } else if (scenario.equals("aes_open")) {
            scenarioAes(size, journal, false);
        } else if (scenario.equals("ed25519_sign")) {
            scenarioEd25519(size, journal, true);
        } else if (scenario.equals("ed25519_verify")) {
            scenarioEd25519(size, journal, false);
        } else if (scenario.equals("hpke_seal")) {
            scenarioHpkeSeal(size, journal);
        } else if (scenario.equals("gzip_compress_text")) {
            scenarioGzip(size, journal, "text", true);
        } else if (scenario.equals("gzip_decompress_text")) {
            scenarioGzip(size, journal, "text", false);
        } else if (scenario.equals("gzip_compress_random")) {
            scenarioGzip(size, journal, "random", true);
        } else if (scenario.equals("gzip_decompress_random")) {
            scenarioGzip(size, journal, "random", false);
        } else {
            throw new IllegalArgumentException("unknown scenario: " + scenario);
        }
    }

    static void scenarioSha256(long size, FileOutputStream journal) throws Exception {
        final Path src = source(size);
        final String expected = baselineSha256File(src);
        if (!expected.equals(nativeSha256File(src.toString()))) {
            throw new AssertionError("sha256 mismatch at " + size + ": " + nativeLastError());
        }
        final Path dummy = workDir.resolve("dummy.bin");
        runPair(journal, "sha256", size, new Op() {
            public void prepare() {}
            public void run() throws Exception { baselineSha256File(src); }
        }, new Op() {
            public void prepare() {}
            public void run() throws Exception {
                ffiCallsThisOp++;
                String actual = nativeSha256File(src.toString());
                if (!expected.equals(actual)) throw new AssertionError("rust sha mismatch");
            }
        }, true);
    }

    static void scenarioCopyHashWrite(long size, FileOutputStream journal) throws Exception {
        final Path src = source(size);
        final String expected = baselineSha256File(src);
        final Path beforeDst = workDir.resolve("copy-before.bin");
        final Path afterDst = workDir.resolve("copy-after.bin");
        String rustDigest = nativeCopyHashWrite(src.toString(), afterDst.toString(), false);
        if (!rustDigest.startsWith(expected + ":")) {
            throw new AssertionError("copy_hash_write mismatch: " + rustDigest + " " + nativeLastError());
        }
        if (Files.size(afterDst) != size) throw new AssertionError("copy size mismatch");
        runPair(journal, "copy_hash_write", size, new Op() {
            public void prepare() { runCatchingDelete(beforeDst); }
            public void run() throws Exception {
                String hash = baselineCopyHashWrite(src, beforeDst);
                if (!hash.equals(expected)) throw new AssertionError("baseline copy hash mismatch");
            }
        }, new Op() {
            public void prepare() { runCatchingDelete(afterDst); }
            public void run() throws Exception {
                ffiCallsThisOp++;
                String digest = nativeCopyHashWrite(src.toString(), afterDst.toString(), false);
                if (!digest.startsWith(expected + ":")) throw new AssertionError("rust copy mismatch");
            }
        }, true);
    }

    static void scenarioVerify(long size, FileOutputStream journal) throws Exception {
        final Path src = source(size);
        final String expected = baselineSha256File(src);
        if (!nativeVerifyFile(src.toString(), expected)) {
            throw new AssertionError("rust verify failed");
        }
        runPair(journal, "verify", size, new Op() {
            public void prepare() {}
            public void run() throws Exception {
                if (!baselineSha256File(src).equals(expected)) throw new AssertionError();
            }
        }, new Op() {
            public void prepare() {}
            public void run() throws Exception {
                ffiCallsThisOp++;
                if (!nativeVerifyFile(src.toString(), expected)) throw new AssertionError();
            }
        }, true);
    }

    static void scenarioManifestBuild(long size, FileOutputStream journal) throws Exception {
        final Path src = source(size);
        final String rustManifest = nativeBuildManifest(src.toString(), ENTRY_BLOCK);
        if (rustManifest == null) throw new AssertionError(nativeLastError());
        final BaselineManifest baseline = baselineBuildManifest(src, ENTRY_BLOCK);
        if (!rustManifest.contains(baseline.fileHash)) throw new AssertionError("manifest hash mismatch");
        for (String blockHash : baseline.blockHashes) {
            if (!rustManifest.contains(blockHash)) throw new AssertionError("manifest block mismatch");
        }
        runPair(journal, "manifest_build", size, new Op() {
            public void prepare() {}
            public void run() throws Exception {
                BaselineManifest m = baselineBuildManifest(src, ENTRY_BLOCK);
                if (!m.fileHash.equals(baseline.fileHash)) throw new AssertionError();
            }
        }, new Op() {
            public void prepare() {}
            public void run() throws Exception {
                ffiCallsThisOp++;
                String json = nativeBuildManifest(src.toString(), ENTRY_BLOCK);
                if (json == null || !json.contains(baseline.fileHash)) throw new AssertionError();
            }
        }, true);
    }

    static void scenarioManifestVerify(long size, FileOutputStream journal) throws Exception {
        final Path src = source(size);
        final String manifest = nativeBuildManifest(src.toString(), ENTRY_BLOCK);
        if (!nativeVerifyManifest(src.toString(), manifest)) throw new AssertionError(nativeLastError());
        final BaselineManifest baseline = baselineBuildManifest(src, ENTRY_BLOCK);
        runPair(journal, "manifest_verify", size, new Op() {
            public void prepare() {}
            public void run() throws Exception {
                BaselineManifest m = baselineBuildManifest(src, ENTRY_BLOCK);
                if (!m.fileHash.equals(baseline.fileHash)) throw new AssertionError();
            }
        }, new Op() {
            public void prepare() {}
            public void run() throws Exception {
                ffiCallsThisOp++;
                if (!nativeVerifyManifest(src.toString(), manifest)) throw new AssertionError();
            }
        }, true);
    }

    static void scenarioBlobStoreStream(long size, FileOutputStream journal) throws Exception {
        final Path src = source(size);
        final String expected = baselineSha256File(src);
        final Path beforeDir = workDir.resolve("blobs-before");
        final Path afterDir = workDir.resolve("blobs-after");
        Files.createDirectories(beforeDir);
        Files.createDirectories(afterDir);
        runPair(journal, "blob_store_stream", size, new Op() {
            public void prepare() { runCatchingDelete(beforeDir.resolve(expected)); }
            public void run() throws Exception {
                String hash = baselineBlobStoreStream(src, beforeDir);
                if (!hash.equals(expected)) throw new AssertionError();
            }
        }, new Op() {
            public void prepare() { runCatchingDelete(afterDir.resolve(expected)); }
            public void run() throws Exception {
                Path tmp = Files.createTempFile(afterDir, "blob-", ".part");
                long handle = nativeBlobBegin(tmp.toString(), size);
                ffiCallsThisOp++;
                if (handle == 0) throw new AssertionError(nativeLastError());
                ByteBuffer direct = ByteBuffer.allocateDirect(256 * 1024);
                try (FileChannel channel = FileChannel.open(src, StandardOpenOption.READ)) {
                    while (true) {
                        direct.clear();
                        int read = channel.read(direct);
                        if (read <= 0) break;
                        ffiCallsThisOp++;
                        if (!nativeBlobWriteBuffer(handle, direct, read)) {
                            throw new AssertionError(nativeLastError());
                        }
                    }
                }
                ffiCallsThisOp++;
                String digest = nativeBlobFinish(handle, false);
                if (digest == null) {
                    runCatchingDelete(tmp);
                    throw new AssertionError(nativeLastError());
                }
                String hash = digest.substring(0, digest.indexOf(':'));
                Path target = afterDir.resolve(hash);
                if (!Files.exists(target)) {
                    Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } else {
                    Files.deleteIfExists(tmp);
                }
                if (!hash.equals(expected)) throw new AssertionError();
            }
        }, true);
    }

    static void scenarioBlobStoreDirect(long size, FileOutputStream journal) throws Exception {
        final Path src = source(size);
        final String expected = baselineSha256File(src);
        final Path beforeDir = workDir.resolve("blobs-array-before");
        final Path afterDir = workDir.resolve("blobs-array-after");
        Files.createDirectories(beforeDir);
        Files.createDirectories(afterDir);
        runPair(journal, "blob_store_direct", size, new Op() {
            public void prepare() { runCatchingDelete(beforeDir.resolve(expected)); }
            public void run() throws Exception {
                String hash = baselineBlobStoreStream(src, beforeDir);
                if (!hash.equals(expected)) throw new AssertionError();
            }
        }, new Op() {
            public void prepare() { runCatchingDelete(afterDir.resolve(expected)); }
            public void run() throws Exception {
                Path tmp = Files.createTempFile(afterDir, "blob-", ".part");
                long handle = nativeBlobBegin(tmp.toString(), size);
                ffiCallsThisOp++;
                if (handle == 0) throw new AssertionError(nativeLastError());
                byte[] buffer = new byte[256 * 1024];
                try (InputStream in = new FileInputStream(src.toFile())) {
                    int read;
                    while ((read = in.read(buffer)) > 0) {
                        ffiCallsThisOp++;
                        if (!nativeBlobWriteArray(handle, buffer, 0, read)) {
                            throw new AssertionError(nativeLastError());
                        }
                    }
                }
                ffiCallsThisOp++;
                String digest = nativeBlobFinish(handle, false);
                if (digest == null) {
                    runCatchingDelete(tmp);
                    throw new AssertionError(nativeLastError());
                }
                String hash = digest.substring(0, digest.indexOf(':'));
                Path target = afterDir.resolve(hash);
                if (!Files.exists(target)) {
                    Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } else {
                    Files.deleteIfExists(tmp);
                }
                if (!hash.equals(expected)) throw new AssertionError();
            }
        }, true);
    }

    static void scenarioUploadMemory(long size, FileOutputStream journal) throws Exception {
        final Path src = source(size);
        final String expected = baselineSha256File(src);
        final Path beforeDir = workDir.resolve("blobs-memory-before");
        final Path afterDir = workDir.resolve("blobs-stream-after");
        Files.createDirectories(beforeDir);
        Files.createDirectories(afterDir);
        runPair(journal, "upload_memory", size, new Op() {
            public void prepare() { runCatchingDelete(beforeDir.resolve(expected)); }
            public void run() throws Exception {
                String hash = baselineBlobStoreMemory(src, beforeDir);
                if (!hash.equals(expected)) throw new AssertionError();
            }
        }, new Op() {
            public void prepare() { runCatchingDelete(afterDir.resolve(expected)); }
            public void run() throws Exception {
                Path tmp = Files.createTempFile(afterDir, "blob-", ".part");
                long handle = nativeBlobBegin(tmp.toString(), size);
                ffiCallsThisOp++;
                if (handle == 0) throw new AssertionError(nativeLastError());
                ByteBuffer direct = ByteBuffer.allocateDirect(256 * 1024);
                try (FileChannel channel = FileChannel.open(src, StandardOpenOption.READ)) {
                    while (true) {
                        direct.clear();
                        int read = channel.read(direct);
                        if (read <= 0) break;
                        ffiCallsThisOp++;
                        if (!nativeBlobWriteBuffer(handle, direct, read)) {
                            throw new AssertionError(nativeLastError());
                        }
                    }
                }
                ffiCallsThisOp++;
                String digest = nativeBlobFinish(handle, false);
                if (digest == null) {
                    runCatchingDelete(tmp);
                    throw new AssertionError(nativeLastError());
                }
                String hash = digest.substring(0, digest.indexOf(':'));
                Path target = afterDir.resolve(hash);
                if (!Files.exists(target)) {
                    Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } else {
                    Files.deleteIfExists(tmp);
                }
                if (!hash.equals(expected)) throw new AssertionError();
            }
        }, true);
    }

    static void scenarioHashFfi(long size, FileOutputStream journal, final int chunkSize, final boolean direct) throws Exception {
        final Path src = source(size);
        final String expected = baselineSha256File(src);
        // verify Rust chunked path
        String rust = rustChunkedHash(src, chunkSize, direct);
        if (!expected.equals(rust)) throw new AssertionError("chunked hash mismatch " + nativeLastError());
        String name = "hash_ffi_" + (chunkSize / 1024) + "k_" + (direct ? "direct" : "array");
        runPair(journal, name, size, new Op() {
            public void prepare() {}
            public void run() throws Exception {
                if (!baselineSha256File(src).equals(expected)) throw new AssertionError();
            }
        }, new Op() {
            public void prepare() {}
            public void run() throws Exception {
                String actual = rustChunkedHash(src, chunkSize, direct);
                if (!expected.equals(actual)) throw new AssertionError();
            }
        }, true);
    }

    static String rustChunkedHash(Path src, int chunkSize, boolean direct) throws Exception {
        long handle = nativeHashInit();
        ffiCallsThisOp++;
        if (handle == 0) throw new AssertionError(nativeLastError());
        if (direct) {
            ByteBuffer buffer = ByteBuffer.allocateDirect(chunkSize);
            try (FileChannel channel = FileChannel.open(src, StandardOpenOption.READ)) {
                while (true) {
                    buffer.clear();
                    int read = channel.read(buffer);
                    if (read <= 0) break;
                    ffiCallsThisOp++;
                    if (!nativeHashUpdateBuffer(handle, buffer, read)) throw new AssertionError(nativeLastError());
                }
            }
        } else {
            byte[] buffer = new byte[chunkSize];
            try (InputStream in = new FileInputStream(src.toFile())) {
                int read;
                while ((read = in.read(buffer)) > 0) {
                    ffiCallsThisOp++;
                    if (!nativeHashUpdateArray(handle, buffer, 0, read)) throw new AssertionError(nativeLastError());
                }
            }
        }
        ffiCallsThisOp++;
        String result = nativeHashFinish(handle);
        if (result == null) throw new AssertionError(nativeLastError());
        return result;
    }

    static void scenarioAes(long size, FileOutputStream journal, boolean seal) throws Exception {
        final byte[] key = new byte[32];
        final byte[] nonce = new byte[12];
        final byte[] aad = "atena-bench-aad".getBytes(StandardCharsets.UTF_8);
        new Random(42).nextBytes(key);
        new Random(43).nextBytes(nonce);
        final byte[] plaintext = Files.readAllBytes(source(size));
        final byte[] ciphertext = seal
                ? baselineAesSeal(key, nonce, plaintext, aad)
                : baselineAesSeal(key, nonce, plaintext, aad);
        byte[] rustOut = seal
                ? nativeAesSeal(key, nonce, plaintext, aad)
                : nativeAesOpen(key, nonce, ciphertext, aad);
        if (rustOut == null) throw new AssertionError(nativeLastError());
        if (seal) {
            if (!Arrays.equals(rustOut, ciphertext)) throw new AssertionError("aes seal mismatch");
        } else {
            if (!Arrays.equals(rustOut, plaintext)) throw new AssertionError("aes open mismatch");
        }
        String name = seal ? "aes_seal" : "aes_open";
        runPair(journal, name, size, new Op() {
            public void prepare() {}
            public void run() throws Exception {
                byte[] out = seal ? baselineAesSeal(key, nonce, plaintext, aad)
                        : baselineAesOpen(key, nonce, ciphertext, aad);
                if (out.length == 0) throw new AssertionError();
            }
        }, new Op() {
            public void prepare() {}
            public void run() throws Exception {
                ffiCallsThisOp++;
                byte[] out = seal ? nativeAesSeal(key, nonce, plaintext, aad)
                        : nativeAesOpen(key, nonce, ciphertext, aad);
                if (out == null) throw new AssertionError(nativeLastError());
            }
        }, true);
    }

    static void scenarioEd25519(long size, FileOutputStream journal, boolean sign) throws Exception {
        byte[] seed = new byte[32];
        new Random(7).nextBytes(seed);
        Ed25519PrivateKeyParameters priv = new Ed25519PrivateKeyParameters(seed, 0);
        final byte[] publicKey = priv.generatePublicKey().getEncoded();
        final byte[] message = Files.readAllBytes(source(size));
        final byte[] signature = baselineEd25519Sign(seed, message);
        byte[] rustSig = nativeEd25519Sign(seed, message);
        if (rustSig == null || !Arrays.equals(rustSig, signature)) throw new AssertionError("ed25519 sign mismatch");
        if (!nativeEd25519Verify(publicKey, message, rustSig)) throw new AssertionError("rust verify failed");
        if (!baselineEd25519Verify(publicKey, message, signature)) throw new AssertionError("bc verify failed");
        String name = sign ? "ed25519_sign" : "ed25519_verify";
        runPair(journal, name, size, new Op() {
            public void prepare() {}
            public void run() throws Exception {
                if (sign) {
                    baselineEd25519Sign(seed, message);
                } else if (!baselineEd25519Verify(publicKey, message, signature)) {
                    throw new AssertionError();
                }
            }
        }, new Op() {
            public void prepare() {}
            public void run() throws Exception {
                ffiCallsThisOp++;
                if (sign) {
                    byte[] out = nativeEd25519Sign(seed, message);
                    if (out == null) throw new AssertionError(nativeLastError());
                } else if (!nativeEd25519Verify(publicKey, message, signature)) {
                    throw new AssertionError();
                }
            }
        }, true);
    }

    static void scenarioHpkeSeal(long size, FileOutputStream journal) throws Exception {
        byte[] recipientPrivate = new byte[32];
        new Random(11).nextBytes(recipientPrivate);
        X25519PrivateKeyParameters priv = new X25519PrivateKeyParameters(recipientPrivate, 0);
        final byte[] recipientPublic = priv.generatePublicKey().getEncoded();
        final byte[] info = "atena-hpke-info".getBytes(StandardCharsets.UTF_8);
        final byte[] aad = "atena-hpke-aad".getBytes(StandardCharsets.UTF_8);
        final byte[] plaintext = Files.readAllBytes(source(size));
        byte[] baselineOut = baselineHpkeSeal(recipientPublic, info, aad, plaintext);
        byte[] rustOut = nativeHpkeSealBase(recipientPublic, info, aad, plaintext);
        if (rustOut == null || rustOut.length != baselineOut.length) {
            throw new AssertionError("hpke length mismatch " + nativeLastError());
        }
        if (!Arrays.equals(baselineHpkeOpen(recipientPrivate, rustOut, info, aad), plaintext)) {
            throw new AssertionError("rust hpke output failed BC open");
        }
        if (!Arrays.equals(baselineHpkeOpen(recipientPrivate, baselineOut, info, aad), plaintext)) {
            throw new AssertionError("baseline hpke self-open failed");
        }
        runPair(journal, "hpke_seal", size, new Op() {
            public void prepare() {}
            public void run() throws Exception {
                baselineHpkeSeal(recipientPublic, info, aad, plaintext);
            }
        }, new Op() {
            public void prepare() {}
            public void run() throws Exception {
                ffiCallsThisOp++;
                byte[] out = nativeHpkeSealBase(recipientPublic, info, aad, plaintext);
                if (out == null) throw new AssertionError(nativeLastError());
            }
        }, true);
    }

    static void scenarioGzip(long size, FileOutputStream journal, String kind, boolean compress) throws Exception {
        final Path src = kind.equals("text") ? textFixture(size) : randomFixture(size);
        final Path baselineOut = workDir.resolve("gzip-baseline-" + kind + ".gz");
        final Path rustOut = workDir.resolve("gzip-rust-" + kind + ".gz");
        final Path baselinePlain = workDir.resolve("gzip-baseline-" + kind + ".out");
        final Path rustPlain = workDir.resolve("gzip-rust-" + kind + ".out");
        runCatchingDelete(baselineOut);
        runCatchingDelete(rustOut);
        runCatchingDelete(baselinePlain);
        runCatchingDelete(rustPlain);
        if (compress) {
            baselineGzipCompressFile(src, baselineOut);
            if (!nativeGzipCompressFile(src.toString(), rustOut.toString(), 6)) {
                throw new AssertionError(nativeLastError());
            }
            // Both decoders must restore the original bytes (gzip wire compatibility).
            baselineGzipDecompressFile(rustOut, baselinePlain);
            if (!nativeGzipDecompressFile(rustOut.toString(), rustPlain.toString(), size + 1)) {
                throw new AssertionError(nativeLastError());
            }
            if (!baselineSha256File(src).equals(baselineSha256File(baselinePlain))
                    || !baselineSha256File(src).equals(baselineSha256File(rustPlain))) {
                throw new AssertionError("gzip compress roundtrip mismatch");
            }
        } else {
            baselineGzipCompressFile(src, baselineOut);
            baselineGzipDecompressFile(baselineOut, baselinePlain);
            if (!nativeGzipDecompressFile(baselineOut.toString(), rustPlain.toString(), size + 1)) {
                throw new AssertionError(nativeLastError());
            }
            if (!baselineSha256File(src).equals(baselineSha256File(rustPlain))) {
                throw new AssertionError("gzip decompress mismatch");
            }
        }
        final String name = "gzip_" + (compress ? "compress_" : "decompress_") + kind;
        if (compress) {
            runPair(journal, name, size, new Op() {
                public void prepare() { runCatchingDelete(baselineOut); }
                public void run() throws Exception { baselineGzipCompressFile(src, baselineOut); }
            }, new Op() {
                public void prepare() { runCatchingDelete(rustOut); }
                public void run() throws Exception {
                    ffiCallsThisOp++;
                    if (!nativeGzipCompressFile(src.toString(), rustOut.toString(), 6)) {
                        throw new AssertionError(nativeLastError());
                    }
                }
            }, true);
        } else {
            runPair(journal, name, size, new Op() {
                public void prepare() { runCatchingDelete(baselinePlain); }
                public void run() throws Exception { baselineGzipDecompressFile(baselineOut, baselinePlain); }
            }, new Op() {
                public void prepare() { runCatchingDelete(rustPlain); }
                public void run() throws Exception {
                    ffiCallsThisOp++;
                    if (!nativeGzipDecompressFile(baselineOut.toString(), rustPlain.toString(), size + 1)) {
                        throw new AssertionError(nativeLastError());
                    }
                }
            }, true);
        }
    }

    static void scenarioArgon2(FileOutputStream journal) throws Exception {
        final byte[] passphrase = "correct horse battery staple".getBytes(StandardCharsets.UTF_8);
        final byte[] salt = new byte[16];
        final byte[] secret = new byte[32];
        new Random(5).nextBytes(salt);
        new Random(6).nextBytes(secret);
        final int memoryKb = 64 * 1024;
        final int iterations = 3;
        final int parallelism = 1;
        final int length = 32;
        byte[] baseline = baselineArgon2(passphrase, salt, secret, memoryKb, iterations, parallelism, length);
        byte[] rust = nativeArgon2id(passphrase, salt, secret, memoryKb, iterations, parallelism, length);
        if (rust == null || !Arrays.equals(rust, baseline)) throw new AssertionError("argon2 mismatch " + nativeLastError());
        runPair(journal, "argon2id", 0, new Op() {
            public void prepare() {}
            public void run() throws Exception {
                baselineArgon2(passphrase, salt, secret, memoryKb, iterations, parallelism, length);
            }
        }, new Op() {
            public void prepare() {}
            public void run() throws Exception {
                ffiCallsThisOp++;
                byte[] out = nativeArgon2id(passphrase, salt, secret, memoryKb, iterations, parallelism, length);
                if (out == null) throw new AssertionError(nativeLastError());
            }
        }, true);
    }

    static void scenarioFfiOverhead(FileOutputStream journal) throws Exception {
        final int calls = 20000;
        int warm = 0;
        for (int i = 0; i < 1000; i++) warm += nativeNoop(i);
        if (warm == 0) throw new AssertionError();
        runPair(journal, "ffi_overhead", 0, new Op() {
            public void prepare() {}
            public void run() throws Exception {
                // "before": in-process Kotlin/JVM call (no FFI), 20k iterations.
                int acc = 0;
                for (int i = 0; i < calls; i++) acc += (i + 1);
                if (acc == 0) throw new AssertionError();
            }
        }, new Op() {
            public void prepare() {}
            public void run() throws Exception {
                int acc = 0;
                for (int i = 0; i < calls; i++) {
                    ffiCallsThisOp++;
                    acc += nativeNoop(i);
                }
                if (acc == 0) throw new AssertionError();
            }
        }, true);
    }
}
