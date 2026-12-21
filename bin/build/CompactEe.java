import com.github.luben.zstd.ZstdInputStream;
import com.github.luben.zstd.ZstdOutputStream;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Locale;
import java.util.Objects;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

// PR experiment only. The product still runs from a physical JAR in a separate JVM.
public final class CompactEe {
    private static final String PAYLOAD = "metabase.jar.zst";

    public static void main(String[] args) throws Exception {
        switch (args[0]) {
            case "pack" -> pack(Path.of(args[1]), Path.of(args[2]), Path.of(args[3]));
            case "verify" -> verify(Path.of(args[1]), Path.of(args[2]));
            default -> throw new IllegalArgumentException("Expected pack or verify");
        }
    }

    private static void pack(Path input, Path output, Path classes) throws IOException {
        var manifest = new Manifest();
        var attributes = manifest.getMainAttributes();
        attributes.put(Attributes.Name.MANIFEST_VERSION, "1.0");
        attributes.put(Attributes.Name.MAIN_CLASS, Launcher.class.getName());
        attributes.putValue("Enable-Native-Access", "ALL-UNNAMED");

        var temp = Files.createTempFile(output.toAbsolutePath().getParent(), ".compact-ee-", ".jar");
        try {
            try (var source = new ZipFile(input.toFile());
                 var outer = new JarOutputStream(new BufferedOutputStream(Files.newOutputStream(temp)), manifest)) {
                var launcher = Launcher.class.getName() + ".class";
                outer.putNextEntry(new ZipEntry(launcher));
                Files.copy(classes.resolve(launcher), outer);
                var nativeLibrary = Pattern.compile("[^/]+/[^/]+/libzstd-jni-.*");
                for (var entries = source.entries(); entries.hasMoreElements();) {
                    var entry = entries.nextElement();
                    var name = entry.getName();
                    if (name.startsWith("com/github/luben/zstd/") || nativeLibrary.matcher(name).matches()) {
                        outer.putNextEntry(new ZipEntry(name));
                        try (var bytes = source.getInputStream(entry)) {
                            bytes.transferTo(outer);
                        }
                    }
                }
                // ZIP level 0 frames the Zstd stream without a second compression pass or a spool file.
                outer.setLevel(0);
                outer.putNextEntry(new ZipEntry(PAYLOAD));
                try (var zstd = new ZstdOutputStream(outer, 10).setLong(27).setWorkers(4);
                     var inner = new ZipOutputStream(zstd)) {
                    inner.setComment(source.getComment());
                    for (var entries = source.entries(); entries.hasMoreElements();) {
                        var entry = entries.nextElement();
                        var stored = new ZipEntry(entry);
                        stored.setMethod(ZipEntry.STORED);
                        stored.setCompressedSize(entry.getSize());
                        inner.putNextEntry(stored);
                        try (var bytes = source.getInputStream(entry)) {
                            bytes.transferTo(inner);
                        }
                        inner.closeEntry();
                    }
                }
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
            try (var source = new ZipFile(input.toFile()); var restored = new ZipFile(temp.toFile())) {
                if (source.size() != restored.size() || !Objects.equals(source.getComment(), restored.getComment())) {
                    throw new IOException("JAR entry count or archive comment differs");
                }
                byte[] expected = new byte[64 * 1024];
                byte[] actual = new byte[expected.length];
                var restoredEntries = restored.entries();
                for (var entries = source.entries(); entries.hasMoreElements();) {
                    var entry = entries.nextElement();
                    var copy = restoredEntries.nextElement();
                    if (!entry.getName().equals(copy.getName()) || entry.getSize() != copy.getSize()
                            || !Objects.equals(entry.getComment(), copy.getComment())
                            || !Objects.equals(entry.getLastModifiedTime(), copy.getLastModifiedTime())) {
                        throw new IOException("Entry metadata differs: " + entry.getName());
                    }
                    try (var left = source.getInputStream(entry); var right = restored.getInputStream(copy)) {
                        for (int count; (count = left.readNBytes(expected, 0, expected.length)) != 0;) {
                            if (right.readNBytes(actual, 0, count) != count
                                    || !Arrays.equals(expected, 0, count, actual, 0, count)) {
                                throw new IOException("Entry payload differs: " + entry.getName());
                            }
                        }
                    }
                }
                System.out.println("Entry payload and metadata parity: " + source.size() + " entries");
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    public static final class Launcher {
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
                long unpackNanos = timings ? System.nanoTime() - unpackStart : 0;
                var command = new ArrayList<>(Arrays.asList(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                        "-jar", inner.toString()));
                command.addAll(Arrays.asList(args));
                long childStart = timings ? System.nanoTime() : 0;
                var child = new ProcessBuilder(command).inheritIO().start();
                Runtime.getRuntime().addShutdownHook(new Thread(child::destroy));
                status = child.waitFor();
                if (timings) {
                    long childNanos = System.nanoTime() - childStart;
                    System.err.printf(Locale.ROOT, "Compact EE timings: unpack=%.3f s, child=%.3f s%n",
                            unpackNanos / 1e9, childNanos / 1e9);
                }
            } finally {
                Files.deleteIfExists(inner);
            }
            System.exit(status);
        }
    }
}
