import com.github.luben.zstd.ZstdInputStream;
import com.github.luben.zstd.ZstdOutputStream;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream;
import org.apache.commons.io.IOUtils;
import org.apache.commons.io.output.CloseShieldOutputStream;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.NonWritableChannelException;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.jar.Attributes;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import java.util.regex.Pattern;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

// PR experiment only. The product still runs from a physical JAR in a separate JVM.
public final class CompactEe {
    private static final String PAYLOAD = "metabase.jar.zst";
    private static final String LAUNCHER = Launcher.class.getName() + ".class";
    private static final String LAZY = "Compact-EE-Lazy";
    private static final Pattern ZSTD_NATIVE = Pattern.compile("[^/]+/[^/]+/libzstd-jni-.*");
    private static final Pattern VERSIONED = Pattern.compile("META-INF/versions/\\d+/(.+)");

    private enum Profile {
        SMALL, MEDIUM, MEDIUM_FAST, MEDIUM_LEAN, LARGE, CLASSES_HOT;

        private static final List<String> SMALL_PACKAGES = List.of(
                "clojure/", "tech/", "malli/", "toucan2/", "ham_fisted/", "taoensso/", "it/",
                "org/opensaml/", "org/bouncycastle/", "org/openxmlformats/", "io/opentelemetry/", "com/databricks/");

        static Profile selected() {
            var name = System.getenv("COMPACT_PROFILE");
            if (name == null) {
                return CLASSES_HOT;
            }
            return switch (name) {
                case "small" -> SMALL;
                case "medium" -> MEDIUM;
                case "medium-fast" -> MEDIUM_FAST;
                case "medium-lean" -> MEDIUM_LEAN;
                case "large" -> LARGE;
                default -> throw new IllegalArgumentException(
                        "Expected COMPACT_PROFILE=small, medium, medium-fast, medium-lean or large");
            };
        }

        boolean optimizedMedium() {
            return this == MEDIUM_FAST || this == MEDIUM_LEAN;
        }

        boolean includesClass(String name) {
            if (this == CLASSES_HOT) {
                return true;
            }
            for (var prefix : SMALL_PACKAGES) {
                if (name.startsWith(prefix)) {
                    return true;
                }
            }
            return (this != SMALL && (name.startsWith("com/oracle/") || name.startsWith("software/amazon/")))
                    || (this == LARGE && name.startsWith("org/apache/"));
        }
    }

    public static void main(String[] args) throws Exception {
        switch (args[0]) {
            case "pack" -> pack(Path.of(args[1]), Path.of(args[2]), Path.of(args[3]),
                    "true".equals(System.getenv("COMPACT_LAZY")));
            case "verify" -> verify(Path.of(args[1]), Path.of(args[2]), Profile.selected());
            case "stage" -> stage(Path.of(args[1]), Path.of(args[2]), Path.of(args[3]), Profile.selected());
            default -> throw new IllegalArgumentException("Expected pack, verify or stage");
        }
    }

    private static boolean zstdBootstrap(String name) {
        return name.startsWith("com/github/luben/zstd/") || ZSTD_NATIVE.matcher(name).matches();
    }

    private static String baseName(String name) {
        var version = VERSIONED.matcher(name);
        return version.matches() ? version.group(1) : name;
    }

    private static boolean leanAws(String name) {
        return name.startsWith("software/amazon/awssdk/services/glue/")
                || name.startsWith("software/amazon/awssdk/services/datazone/");
    }

    private static boolean hot(String name, Profile profile) {
        name = baseName(name);
        if (zstdBootstrap(name) || (profile == Profile.MEDIUM_LEAN && leanAws(name))) {
            return false;
        }
        // Plugin discovery, Instance Analytics and GraalPy read the JAR that holds the sentinel.
        return (name.endsWith(".class") && profile.includesClass(name))
                || name.equals(JarFile.MANIFEST_NAME) || name.equals(".keep-me")
                || name.startsWith("metabase/") || name.startsWith("metabase_enterprise/")
                || name.startsWith("instance_analytics/")
                || name.startsWith("python-sources/") || name.startsWith("META-INF/resources/");
    }

    private static Manifest launcherManifest(Manifest original, boolean lazy) {
        var manifest = new Manifest();
        var attributes = manifest.getMainAttributes();
        attributes.put(Attributes.Name.MANIFEST_VERSION, "1.0");
        attributes.put(Attributes.Name.MAIN_CLASS, Launcher.class.getName());
        attributes.putValue("Enable-Native-Access", "ALL-UNNAMED");
        if (lazy) {
            attributes.putValue(LAZY, "true");
            var multiRelease = original.getMainAttributes().getValue(Attributes.Name.MULTI_RELEASE);
            if (multiRelease != null) {
                attributes.put(Attributes.Name.MULTI_RELEASE, multiRelease);
            }
        }
        return manifest;
    }

    private static void copyStoredEntry(ZipFile source, ZipEntry entry, ZipOutputStream destination) throws IOException {
        copyStoredEntry(source, entry, destination, null);
    }

    private static void copyStoredEntry(ZipFile source, ZipEntry entry, ZipOutputStream destination, byte[] buffer)
            throws IOException {
        destination.putNextEntry(stored(new ZipEntry(entry)));
        try (var bytes = source.getInputStream(entry)) {
            if (buffer == null) {
                bytes.transferTo(destination);
            } else {
                IOUtils.copyLarge(bytes, destination, buffer);
            }
        }
        destination.closeEntry();
    }

    private static ZipEntry stored(ZipEntry entry) {
        entry.setMethod(ZipEntry.STORED);
        entry.setCompressedSize(entry.getSize());
        return entry;
    }

    private static org.apache.commons.compress.archivers.zip.ZipFile openRawZip(Path path) throws IOException {
        return org.apache.commons.compress.archivers.zip.ZipFile.builder().setPath(path).get();
    }

    private static void logPhase(String phase, long start, long end) {
        System.out.printf(Locale.ROOT, "Compact EE %s: %.3f s%n", phase, (end - start) / 1e9);
    }

    private static void pack(Path input, Path output, Path classes, boolean lazy) throws IOException {
        var temp = Files.createTempFile(output.toAbsolutePath().getParent(), ".compact-ee-", ".jar");
        try {
            try (var source = new JarFile(input.toFile())) {
                long coldStart;
                long hotStart;
                long finishStart;
                try (var outer = new ZipArchiveOutputStream(new BufferedOutputStream(Files.newOutputStream(temp)))) {
                    writeOuterHeader(outer, source.getManifest(), classes, lazy);
                    coldStart = System.nanoTime();
                    copyCold(input, outer, lazy, Profile.CLASSES_HOT);
                    hotStart = System.nanoTime();
                    openPayload(outer);
                    try (var zstd = zstdFrame(outer, 4);
                         var inner = new ZipOutputStream(zstd)) {
                        inner.setComment(source.getComment());
                        for (var entries = source.entries(); entries.hasMoreElements();) {
                            var entry = entries.nextElement();
                            if (!lazy || hot(entry.getName(), Profile.CLASSES_HOT)) {
                                copyStoredEntry(source, entry, inner);
                            }
                        }
                    }
                    finishStart = System.nanoTime();
                    outer.closeArchiveEntry();
                    outer.finish();
                }
                long finishEnd = System.nanoTime();
                logPhase("cold resource raw-copy", coldStart, hotStart);
                logPhase("hot Zstd through frame close", hotStart, finishStart);
                logPhase("outer ZIP finalization", finishStart, finishEnd);
            }
            Files.move(temp, output);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static void writeOuterHeader(ZipArchiveOutputStream outer, Manifest manifest, Path classes,
                                         boolean lazy) throws IOException {
        outer.putArchiveEntry(new ZipArchiveEntry(JarFile.MANIFEST_NAME));
        launcherManifest(manifest, lazy).write(outer);
        outer.closeArchiveEntry();
        outer.putArchiveEntry(new ZipArchiveEntry(LAUNCHER));
        Files.copy(classes.resolve(LAUNCHER), outer);
        outer.closeArchiveEntry();
    }

    // Reuse nearby bytes across the raw ZIP reader's small seeks without skipping local metadata.
    private static final class RawZipChannel implements SeekableByteChannel {
        private final FileChannel file;
        private final ByteBuffer buffer = ByteBuffer.allocateDirect(128 * 1024);
        private long position;
        private long bufferStart;

        RawZipChannel(Path path) throws IOException {
            file = FileChannel.open(path);
            buffer.limit(0);
        }

        @Override public int read(ByteBuffer target) throws IOException {
            if (!target.hasRemaining()) {
                return 0;
            }
            if (position < bufferStart || position - bufferStart >= buffer.limit()) {
                buffer.clear();
                bufferStart = position;
                int read = file.read(buffer, position);
                buffer.flip();
                if (read <= 0) {
                    return read;
                }
            }
            int offset = (int) (position - bufferStart);
            int count = Math.min(target.remaining(), buffer.limit() - offset);
            target.put(buffer.slice(offset, count));
            position += count;
            return count;
        }

        @Override public SeekableByteChannel position(long offset) {
            if (offset < 0) {
                throw new IllegalArgumentException("Negative ZIP offset");
            }
            position = offset;
            return this;
        }

        @Override public long position() { return position; }
        @Override public long size() throws IOException { return file.size(); }
        @Override public boolean isOpen() { return file.isOpen(); }
        @Override public void close() throws IOException { file.close(); }
        @Override public int write(ByteBuffer source) { throw new NonWritableChannelException(); }
        @Override public SeekableByteChannel truncate(long size) { throw new NonWritableChannelException(); }
    }

    private static void copyCold(Path input, ZipArchiveOutputStream outer, boolean lazy, Profile profile)
            throws IOException {
        try (var channel = profile.optimizedMedium() ? new RawZipChannel(input) : null;
             var raw = channel == null ? openRawZip(input)
                     : org.apache.commons.compress.archivers.zip.ZipFile.builder().setSeekableByteChannel(channel).get()) {
            for (var entries = raw.getEntries(); entries.hasMoreElements();) {
                var entry = entries.nextElement();
                var name = entry.getName();
                var baseName = baseName(name);
                if (baseName.equals(LAUNCHER) || baseName.equals(PAYLOAD)) {
                    throw new IOException("Input entry conflicts with compact launcher: " + name);
                }
                if (lazy ? !hot(name, profile) : zstdBootstrap(name)) {
                    try (var bytes = raw.getRawInputStream(entry)) {
                        outer.addRawArchiveEntry(entry, bytes);
                    }
                }
            }
        }
    }

    private static void openPayload(ZipArchiveOutputStream outer) throws IOException {
        // ZIP level 0 frames the Zstd bytes without a second compression pass.
        outer.setLevel(0);
        outer.putArchiveEntry(new ZipArchiveEntry(PAYLOAD));
    }

    private static ZstdOutputStream zstdFrame(OutputStream bytes, int workers) throws IOException {
        return zstdFrame(bytes, workers, 10);
    }

    private static ZstdOutputStream zstdFrame(OutputStream bytes, int workers, int level) throws IOException {
        return new ZstdOutputStream(CloseShieldOutputStream.wrap(bytes), level).setLong(27).setWorkers(workers);
    }

    private static boolean dependencyClass(String name, Profile profile) {
        return name.endsWith(".class") && !name.endsWith("module-info.class") && hot(name, profile)
                && !name.startsWith("/") && !name.startsWith("metabase/")
                && !name.startsWith("metabase_enterprise/");
    }

    private static Set<String> stageClasses(List<Path> dependencies, ZipOutputStream inner, Path timings,
                                            Profile profile) throws IOException {
        var unique = new HashSet<String>();
        var duplicates = new HashSet<String>();
        for (var path : dependencies) {
            try (var jar = new ZipFile(path.toFile())) {
                jar.stream().map(ZipEntry::getName).filter(name -> dependencyClass(name, profile)).forEach(name -> {
                    if (!unique.add(name)) {
                        duplicates.add(name);
                    }
                });
            }
        }
        unique.removeAll(duplicates);
        var staged = new HashSet<String>();
        for (var path : dependencies) {
            try (var jar = new ZipFile(path.toFile())) {
                for (var entries = jar.entries(); entries.hasMoreElements();) {
                    var entry = entries.nextElement();
                    // The uberjar raw-copies unambiguous DEFLATED entries with their original metadata.
                    if (entry.getMethod() == ZipEntry.DEFLATED && unique.contains(entry.getName())) {
                        copyStoredEntry(jar, entry, inner);
                        if (staged.isEmpty()) {
                            Files.writeString(timings, Long.toString(System.currentTimeMillis()));
                        }
                        staged.add(entry.getName());
                    }
                }
            }
        }
        if (staged.isEmpty()) {
            throw new IOException("No dependency classes staged");
        }
        return staged;
    }

    private static final class FrameSink extends OutputStream {
        private OutputStream frame = OutputStream.nullOutputStream();

        @Override public void write(int value) throws IOException { frame.write(value); }
        @Override public void write(byte[] bytes, int offset, int length) throws IOException {
            frame.write(bytes, offset, length);
        }
    }

    private record HotTail(ByteArrayOutputStream bytes, long start, long end) {}

    private static HotTail compressHotTail(Path stock, ZipOutputStream inner, FrameSink sink, Set<String> staged,
                                          Profile profile) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var source = new JarFile(stock.toFile())) {
            long start = System.nanoTime();
            byte[] buffer = profile.optimizedMedium() ? new byte[16 * 1024] : null;
            try (var tail = profile.optimizedMedium()
                    ? new BufferedOutputStream(zstdFrame(bytes, 4, 7), 128 * 1024)
                    : zstdFrame(bytes, 4)) {
                sink.frame = tail;
                inner.setComment(source.getComment());
                for (var entries = source.entries(); entries.hasMoreElements();) {
                    var entry = entries.nextElement();
                    var name = entry.getName();
                    if (hot(name, profile) && !name.equals(JarFile.MANIFEST_NAME) && !staged.remove(name)) {
                        copyStoredEntry(source, entry, inner, buffer);
                    }
                }
                if (!staged.isEmpty()) {
                    throw new IOException("Staged class is absent from stock: " + staged.iterator().next());
                }
                inner.finish();
            } finally {
                sink.frame = OutputStream.nullOutputStream();
            }
            return new HotTail(bytes, start, System.nanoTime());
        }
    }

    private static void stage(Path stock, Path work, Path classes, Profile profile) throws Exception {
        long stageStart = System.nanoTime();
        var dependencies = Arrays.stream(Files.readString(work.resolve("classpath")).strip()
                        .split(Pattern.quote(File.pathSeparator)))
                .filter(path -> path.endsWith(".jar")).map(Path::of).distinct().toList();
        var frame = work.resolve("dependencies.zst");
        var sink = new FrameSink();
        try (var inner = new ZipOutputStream(sink)) {
            // Reserve a fixed local-record length so the dependency ZIP offsets don't need to be rewritten.
            var manifest = new ZipEntry(JarFile.MANIFEST_NAME);
            var padding = new byte[4096];
            var crc = new CRC32();
            crc.update(padding);
            manifest.setCrc(crc.getValue());
            manifest.setSize(padding.length);
            manifest.setTimeLocal(LocalDateTime.of(2000, 1, 1, 0, 0));
            inner.putNextEntry(stored(manifest));
            inner.write(padding);
            inner.closeEntry();

            Set<String> staged;
            try (var bytes = new BufferedOutputStream(Files.newOutputStream(frame)); var zstd = zstdFrame(bytes, 1)) {
                sink.frame = zstd;
                staged = stageClasses(dependencies, inner, work.resolve("zstd-start"), profile);
            }
            long zstdEndNanos = System.nanoTime();
            long zstdEnd = System.currentTimeMillis();
            int stagedCount = staged.size();
            while (!Files.exists(work.resolve("stock-ready"))) {
                Thread.sleep(25);
            }
            var output = work.resolve("staged.jar");
            try (var source = new JarFile(stock.toFile());
                 var outer = new ZipArchiveOutputStream(new BufferedOutputStream(Files.newOutputStream(output)));
                 var tailWorker = Executors.newSingleThreadExecutor()) {
                writeOuterHeader(outer, source.getManifest(), classes, true);
                var manifestFrame = new ByteArrayOutputStream();
                // Finalize the manifest entry before the worker uses it in the central directory.
                writeManifestFrame(source, manifest, padding.length, manifestFrame);
                var pendingTail = tailWorker.submit(() -> compressHotTail(stock, inner, sink, staged, profile));
                long coldStart = System.nanoTime();
                copyCold(stock, outer, true, profile);
                long coldEnd = System.nanoTime();
                openPayload(outer);
                manifestFrame.writeTo(outer);
                long reused = Files.copy(frame, outer);
                long framesCopied = System.nanoTime();
                var tail = pendingTail.get();
                long tailCopyStart = System.nanoTime();
                tail.bytes().writeTo(outer);
                long finishStart = System.nanoTime();
                outer.closeArchiveEntry();
                outer.finish();
                long finishEnd = System.nanoTime();
                logPhase("cold resource raw-copy", coldStart, coldEnd);
                logPhase("manifest and staged frame copy", coldEnd, framesCopied);
                logPhase("remaining hot Zstd through frame close", tail.start(), tail.end());
                long overlapStart = Math.max(coldStart, tail.start());
                long overlapEnd = Math.min(coldEnd, tail.end());
                logPhase("cold/tail overlap", overlapStart, Math.max(overlapStart, overlapEnd));
                logPhase("remaining hot frame copy", tailCopyStart, finishStart);
                logPhase("outer ZIP finalization", finishStart, finishEnd);
                System.out.printf("Reused %,d staged Zstd bytes for %,d classes without re-encoding%n", reused, stagedCount);
            }
            long compactReady = System.nanoTime();
            Files.writeString(work.resolve("staged-times"), zstdEnd + " " + System.currentTimeMillis());
            if (profile != Profile.CLASSES_HOT) {
                logPhase("stage through JAR ready (excludes verification)", stageStart, compactReady);
                logPhase("residual after dependency Zstd (no EE build overlap)", zstdEndNanos, compactReady);
            }
        }
        verify(stock, work.resolve("staged.jar"), profile);
    }

    private static byte[] manifestRecord(ZipEntry entry, byte[] body) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(entry);
            zip.write(body);
            zip.closeEntry();
            return bytes.toByteArray();
        }
    }

    private static void writeManifestFrame(JarFile source, ZipEntry manifest, int reservedBody,
                                           OutputStream output) throws IOException {
        var stock = source.getJarEntry(JarFile.MANIFEST_NAME);
        byte[] body;
        try (var bytes = source.getInputStream(stock)) {
            body = bytes.readAllBytes();
        }
        // JDK 25 reads the entry's current metadata when writing the central directory at finish().
        manifest.setSize(stock.getSize());
        manifest.setCrc(stock.getCrc());
        manifest.setLastModifiedTime(stock.getLastModifiedTime());
        manifest.setComment(stock.getComment());
        manifest.setExtra(stock.getExtra());
        stored(manifest);
        int reservedRecord = 30 + JarFile.MANIFEST_NAME.length() + reservedBody;
        int extraLength = reservedRecord - manifestRecord(new ZipEntry(manifest), body).length;
        if (extraLength < 4) {
            throw new IOException("Stock manifest exceeds the reserved local ZIP record");
        }
        var original = manifest.getExtra();
        int offset = original == null ? 0 : original.length;
        var extra = original == null ? new byte[extraLength] : Arrays.copyOf(original, offset + extraLength);
        extra[offset] = (byte) 0xde;
        extra[offset + 1] = (byte) 0xc0;
        extra[offset + 2] = (byte) (extraLength - 4);
        extra[offset + 3] = (byte) ((extraLength - 4) >>> 8);
        var local = new ZipEntry(manifest);
        local.setExtra(extra);
        var record = manifestRecord(local, body);
        if (record.length != reservedRecord) {
            throw new IOException("Stock manifest local ZIP record length differs from reservation");
        }
        try (var zstd = zstdFrame(output, 4)) {
            zstd.write(record);
        }
    }

    private static void verify(Path input, Path compact, Profile profile) throws IOException {
        var temp = Files.createTempFile("compact-ee-verify-", ".jar");
        try {
            Launcher.unpack(compact, temp);
            try (var records = new ZipInputStream(new BufferedInputStream(Files.newInputStream(temp)))) {
                var first = records.getNextEntry();
                if (first == null || !JarFile.MANIFEST_NAME.equals(first.getName())) {
                    throw new IOException("Inner JAR manifest must be the first local ZIP record");
                }
            }
            try (var source = new JarFile(input.toFile()); var outer = new JarFile(compact.toFile());
                 var inner = new ZipFile(temp.toFile());
                 var rawSource = openRawZip(input); var rawOuter = openRawZip(compact)) {
                boolean lazy = Launcher.isLazy(outer);
                if (profile != Profile.CLASSES_HOT && !lazy) {
                    throw new IOException("Selective profiles require the classes-hot launcher");
                }
                if (!launcherManifest(source.getManifest(), lazy).equals(outer.getManifest())
                        || outer.getEntry(LAUNCHER) == null
                        || !Objects.equals(source.getComment(), inner.getComment())) {
                    throw new IOException("Launcher manifest, class or archive comment differs");
                }
                if (lazy) {
                    var favicon = "frontend_client/app/assets/img/favicon.ico";
                    var driver = "org/postgresql/Driver.class";
                    boolean driverHot = profile == Profile.CLASSES_HOT;
                    boolean driverInside = inner.getEntry(driver) != null;
                    boolean driverOutside = outer.getEntry(driver) != null;
                    if (Files.size(compact) >= Files.size(input)
                            || outer.getEntry(favicon) == null || inner.getEntry(favicon) != null
                            || driverInside != driverHot || driverOutside == driverHot
                            || inner.getEntry("metabase/core/bootstrap.class") == null
                            || (profile != Profile.CLASSES_HOT
                                && (inner.getEntry("metabase/.keep-me") == null
                                    || inner.getEntry("clojure/lang/PersistentArrayMap.class") == null))) {
                        throw new IOException("Classes-hot JAR did not shrink or required entries are misplaced");
                    }
                }
                byte[] expected = new byte[64 * 1024];
                byte[] actual = new byte[expected.length];
                var innerNames = new HashSet<String>();
                int outerCount = 3; // Launcher manifest, launcher class and Zstd payload.
                for (var entries = source.entries(); entries.hasMoreElements();) {
                    var entry = entries.nextElement();
                    var name = entry.getName();
                    if (lazy && name.startsWith("instance_analytics/")
                            && (inner.getEntry(name) == null || outer.getEntry(name) != null)) {
                        throw new IOException("Instance Analytics must be in the extracted JAR: " + name);
                    }
                    boolean hot = lazy && hot(name, profile);
                    if (profile == Profile.MEDIUM_LEAN && leanAws(baseName(name))
                            && (hot || inner.getEntry(name) != null)) {
                        throw new IOException("Lean AWS entry must be raw in the outer JAR: " + name);
                    }
                    if (!lazy || hot) {
                        if (!innerNames.add(name)) {
                            throw new IOException("Duplicate hot entry: " + name);
                        }
                        compareEntry(source, entry, inner, inner.getEntry(name), expected, actual);
                    }
                    if (lazy ? !hot : zstdBootstrap(name)) {
                        compareEntry(source, entry, outer, outer.getEntry(name), expected, actual);
                        var original = rawSource.getEntry(name);
                        var copy = rawOuter.getEntry(name);
                        if (original.getMethod() != copy.getMethod()
                                || original.getCompressedSize() != copy.getCompressedSize()) {
                            throw new IOException("Entry compression differs: " + name);
                        }
                        try (var left = rawSource.getRawInputStream(original);
                             var right = rawOuter.getRawInputStream(copy)) {
                            if (!IOUtils.contentEquals(left, right)) {
                                throw new IOException("Compressed entry payload differs: " + name);
                            }
                        }
                        outerCount++;
                    }
                }
                if (inner.size() != innerNames.size() || outer.size() != outerCount) {
                    throw new IOException("Unexpected JAR entries");
                }
                System.out.printf("%s entry payload and metadata parity: %d entries%n",
                        profile != Profile.CLASSES_HOT ? profile.name() : lazy ? "Classes-hot" : "Full", source.size());
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static void compareEntry(ZipFile source, ZipEntry entry, ZipFile archive, ZipEntry copy,
                                     byte[] expected, byte[] actual) throws IOException {
        if (copy == null || !entry.getName().equals(copy.getName()) || entry.getSize() != copy.getSize()
                || !Objects.equals(entry.getComment(), copy.getComment())
                || !Objects.equals(entry.getLastModifiedTime(), copy.getLastModifiedTime())) {
            throw new IOException("Entry metadata differs: " + entry.getName());
        }
        try (var left = source.getInputStream(entry); var right = archive.getInputStream(copy)) {
            for (int count; (count = left.readNBytes(expected, 0, expected.length)) != 0;) {
                if (right.readNBytes(actual, 0, count) != count
                        || !Arrays.equals(expected, 0, count, actual, 0, count)) {
                    throw new IOException("Entry payload differs: " + entry.getName());
                }
            }
        }
    }

    public static final class Launcher {
        private static boolean isLazy(JarFile outer) throws IOException {
            return "true".equals(outer.getManifest().getMainAttributes().getValue(LAZY));
        }

        private static void addChildArguments(ArrayList<String> command, Path compact, Path inner) throws IOException {
            try (var outer = new JarFile(compact.toFile())) {
                if (!isLazy(outer)) {
                    command.add("-jar");
                    command.add(inner.toString());
                    return;
                }
            }
            try (var hotJar = new JarFile(inner.toFile())) {
                var attributes = hotJar.getManifest().getMainAttributes();
                // The classpath launch does not apply java -jar's manifest options.
                for (var key : new String[] {"Add-Exports", "Add-Opens"}) {
                    var value = attributes.getValue(key);
                    if (value != null) {
                        for (var target : value.trim().split("\\s+")) {
                            command.add("--" + key.toLowerCase(Locale.ROOT) + "=" + target + "=ALL-UNNAMED");
                        }
                    }
                }
                var nativeAccess = attributes.getValue("Enable-Native-Access");
                if (nativeAccess != null) {
                    command.add("--enable-native-access=" + nativeAccess);
                }
                command.add("-cp");
                command.add(inner + File.pathSeparator + compact);
                command.add(attributes.getValue(Attributes.Name.MAIN_CLASS));
            }
        }
        private static void unpack(Path compact, Path target) throws IOException {
            try (var jar = new ZipFile(compact.toFile());
                 var bytes = new ZstdInputStream(jar.getInputStream(jar.getEntry(PAYLOAD)))) {
                // Write into the private file rather than replacing it with a new file.
                try (var out = Files.newOutputStream(target)) {
                    bytes.transferTo(out);
                }
            }
        }

        public static void main(String[] args) throws Exception {
            var compact = Path.of(Launcher.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            var payloadDir = System.getProperty("compact.payloadDir");
            Path inner;
            if (payloadDir == null) {
                inner = Files.createTempFile("compact-ee-", ".jar");
            } else {
                var directory = Path.of(payloadDir);
                if (!directory.isAbsolute()) {
                    throw new IllegalArgumentException("compact.payloadDir must be an absolute path");
                }
                inner = Files.createTempFile(directory, "compact-ee-", ".jar");
            }
            inner.toFile().deleteOnExit();
            boolean timings = Boolean.getBoolean("compact.timings");
            int status;
            try {
                long unpackStart = timings ? System.nanoTime() : 0;
                unpack(compact, inner);
                if (timings) {
                    System.err.printf(Locale.ROOT, "Compact EE unpack: %.3f s, %d bytes%n",
                            (System.nanoTime() - unpackStart) / 1e9, Files.size(inner));
                }
                var command = new ArrayList<String>();
                command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
                command.add("-Djava.io.tmpdir=" + System.getProperty("java.io.tmpdir"));
                addChildArguments(command, compact, inner);
                command.addAll(Arrays.asList(args));
                var child = new ProcessBuilder(command).inheritIO().start();
                Runtime.getRuntime().addShutdownHook(new Thread(child::destroy));
                status = child.waitFor();
            } finally {
                Files.deleteIfExists(inner);
            }
            System.exit(status);
        }
    }
}
