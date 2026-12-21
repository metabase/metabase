import com.github.luben.zstd.ZstdInputStream;
import com.github.luben.zstd.ZstdOutputStream;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream;
import org.apache.commons.io.IOUtils;
import org.apache.commons.io.output.CloseShieldOutputStream;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Locale;
import java.util.Objects;
import java.util.jar.Attributes;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

// PR experiment only. The product still runs from a physical JAR in a separate JVM.
public final class CompactEe {
    private static final String PAYLOAD = "metabase.jar.zst";
    private static final String LAUNCHER = Launcher.class.getName() + ".class";
    private static final String LAZY = "Compact-EE-Lazy";
    private static final Pattern ZSTD_NATIVE = Pattern.compile("[^/]+/[^/]+/libzstd-jni-.*");
    private static final Pattern VERSIONED = Pattern.compile("META-INF/versions/\\d+/(.+)");

    public static void main(String[] args) throws Exception {
        switch (args[0]) {
            case "pack" -> pack(Path.of(args[1]), Path.of(args[2]), Path.of(args[3]),
                    "true".equals(System.getenv("COMPACT_LAZY")));
            case "verify" -> verify(Path.of(args[1]), Path.of(args[2]));
            default -> throw new IllegalArgumentException("Expected pack or verify");
        }
    }

    private static boolean zstdBootstrap(String name) {
        return name.startsWith("com/github/luben/zstd/") || ZSTD_NATIVE.matcher(name).matches();
    }

    private static boolean hot(String name) {
        var version = VERSIONED.matcher(name);
        if (version.matches()) {
            name = version.group(1);
        }
        if (zstdBootstrap(name)) {
            return false;
        }
        // Plugin discovery, Instance Analytics and GraalPy read the JAR that holds the sentinel.
        return name.endsWith(".class") || name.equals(JarFile.MANIFEST_NAME) || name.equals(".keep-me")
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
        var copy = new ZipEntry(entry);
        copy.setMethod(ZipEntry.STORED);
        copy.setCompressedSize(entry.getSize());
        destination.putNextEntry(copy);
        try (var bytes = source.getInputStream(entry)) {
            bytes.transferTo(destination);
        }
        destination.closeEntry();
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
                    outer.putArchiveEntry(new ZipArchiveEntry(JarFile.MANIFEST_NAME));
                    launcherManifest(source.getManifest(), lazy).write(outer);
                    outer.closeArchiveEntry();
                    outer.putArchiveEntry(new ZipArchiveEntry(LAUNCHER));
                    Files.copy(classes.resolve(LAUNCHER), outer);
                    outer.closeArchiveEntry();

                    coldStart = System.nanoTime();
                    try (var raw = openRawZip(input)) {
                        for (var entries = raw.getEntries(); entries.hasMoreElements();) {
                            var entry = entries.nextElement();
                            var name = entry.getName();
                            var version = VERSIONED.matcher(name);
                            var baseName = version.matches() ? version.group(1) : name;
                            if (baseName.equals(LAUNCHER) || baseName.equals(PAYLOAD)) {
                                throw new IOException("Input entry conflicts with compact launcher: " + name);
                            }
                            if (lazy ? !hot(name) : zstdBootstrap(name)) {
                                try (var bytes = raw.getRawInputStream(entry)) {
                                    outer.addRawArchiveEntry(entry, bytes);
                                }
                            }
                        }
                    }
                    hotStart = System.nanoTime();
                    // ZIP level 0 frames the Zstd stream without a second compression pass or a spool file.
                    outer.setLevel(0);
                    outer.putArchiveEntry(new ZipArchiveEntry(PAYLOAD));
                    try (var zstd = new ZstdOutputStream(CloseShieldOutputStream.wrap(outer), 10)
                                 .setLong(27).setWorkers(4);
                         var inner = new ZipOutputStream(zstd)) {
                        inner.setComment(source.getComment());
                        for (var entries = source.entries(); entries.hasMoreElements();) {
                            var entry = entries.nextElement();
                            if (!lazy || hot(entry.getName())) {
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

    private static void verify(Path input, Path compact) throws IOException {
        var temp = Files.createTempFile("compact-ee-verify-", ".jar");
        try {
            Launcher.unpack(compact, temp);
            try (var source = new JarFile(input.toFile()); var outer = new JarFile(compact.toFile());
                 var inner = new ZipFile(temp.toFile());
                 var rawSource = openRawZip(input); var rawOuter = openRawZip(compact)) {
                boolean lazy = Launcher.isLazy(outer);
                if (!launcherManifest(source.getManifest(), lazy).equals(outer.getManifest())
                        || outer.getEntry(LAUNCHER) == null
                        || !Objects.equals(source.getComment(), inner.getComment())) {
                    throw new IOException("Launcher manifest, class or archive comment differs");
                }
                if (lazy) {
                    var favicon = "frontend_client/app/assets/img/favicon.ico";
                    var driver = "org/postgresql/Driver.class";
                    if (Files.size(compact) >= Files.size(input)
                            || outer.getEntry(favicon) == null || inner.getEntry(favicon) != null
                            || inner.getEntry(driver) == null || outer.getEntry(driver) != null
                            || inner.getEntry("metabase/core/bootstrap.class") == null) {
                        throw new IOException("Classes-hot JAR did not shrink or required entries are misplaced");
                    }
                }
                byte[] expected = new byte[64 * 1024];
                byte[] actual = new byte[expected.length];
                var innerEntries = inner.entries();
                int outerCount = 3; // Launcher manifest, launcher class and Zstd payload.
                for (var entries = source.entries(); entries.hasMoreElements();) {
                    var entry = entries.nextElement();
                    var name = entry.getName();
                    if (lazy && name.startsWith("instance_analytics/")
                            && (inner.getEntry(name) == null || outer.getEntry(name) != null)) {
                        throw new IOException("Instance Analytics must be in the extracted JAR: " + name);
                    }
                    if (!lazy || hot(name)) {
                        compareEntry(source, entry, inner, innerEntries.hasMoreElements() ? innerEntries.nextElement() : null,
                                expected, actual);
                    }
                    if (lazy ? !hot(name) : zstdBootstrap(name)) {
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
                if (innerEntries.hasMoreElements() || outer.size() != outerCount) {
                    throw new IOException("Unexpected JAR entries");
                }
                System.out.printf("%s entry payload and metadata parity: %d entries%n",
                        lazy ? "Classes-hot" : "Full", source.size());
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
