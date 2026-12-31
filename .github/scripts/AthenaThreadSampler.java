import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.util.regex.Pattern;

public final class AthenaThreadSampler {
    private static final int MAX_THREADS = 8;
    private static final int MAX_FRAMES = 12;
    private static final Pattern APP_CLASS = Pattern.compile(
            "(?:metabase|metabase_enterprise|mb\\.hawk|com\\.amazon\\.athena\\.jdbc|software\\.amazon\\.awssdk|com\\.amazonaws)\\..+");
    private static final Pattern WAIT_CLASS = Pattern.compile(
            "(?:java\\.(?:net\\..+|util\\.concurrent\\..+|lang\\.Thread)|sun\\.nio\\.ch\\..+|jdk\\.internal\\.misc\\.Unsafe)");
    private static final Pattern TEST_CLASS = Pattern.compile("metabase(?:_enterprise)?\\..*_test(?:[.$].*)?");
    private static final Pattern SYMBOL = Pattern.compile("[A-Za-z0-9_.$<>]{1,180}");

    public static void premain(String delays) {
        try {
            String[] intervals = delays.split(",", -1);
            if (intervals.length != 2) {
                return;
            }
            long first = Long.parseLong(intervals[0]);
            long second = Long.parseLong(intervals[1]);
            if (first <= 0 || second <= 0) {
                return;
            }
            // A daemon samples only its own JVM and cannot keep the partition alive.
            Thread sampler = new Thread(() -> {
                try {
                    Thread.sleep(first);
                    sample(1);
                    Thread.sleep(second);
                    sample(2);
                } catch (Throwable ignored) {
                    // Diagnostic failures must not emit exception text or affect test results.
                }
            });
            sampler.setDaemon(true);
            sampler.start();
        } catch (Throwable ignored) {
            // A sampler that cannot start must not stop the test JVM.
        }
    }

    private static void sample(int number) {
        var bean = ManagementFactory.getThreadMXBean();
        ThreadInfo[] threads = bean.getThreadInfo(bean.getAllThreadIds(), 128);
        StringBuilder output = new StringBuilder("Athena thread sample ").append(number).append('\n');
        int printed = 0;
        // Give active test stacks priority over background driver workers.
        for (boolean testsFirst : new boolean[] {true, false}) {
            for (ThreadInfo thread : threads) {
                if (thread == null || printed == MAX_THREADS) {
                    continue;
                }
                StackTraceElement[] stack = thread.getStackTrace();
                String test = null;
                boolean relevant = false;
                for (StackTraceElement frame : stack) {
                    String name = frame.getClassName();
                    relevant |= APP_CLASS.matcher(name).matches();
                    if (test == null && TEST_CLASS.matcher(name).matches()) {
                        test = symbol(frame);
                    }
                }
                if (!relevant || (test != null) != testsFirst) {
                    continue;
                }
                printed++;
                output.append("  state: ").append(thread.getThreadState()).append('\n');
                if (test != null) {
                    output.append("  active test: ").append(test).append('\n');
                }
                int frames = 0;
                for (StackTraceElement frame : stack) {
                    String name = frame.getClassName();
                    if (APP_CLASS.matcher(name).matches() || WAIT_CLASS.matcher(name).matches()) {
                        String symbol = symbol(frame);
                        if (symbol != null) {
                            output.append("    at ").append(symbol).append('\n');
                            if (++frames == MAX_FRAMES) {
                                break;
                            }
                        }
                    }
                }
            }
        }
        System.err.print(output);
    }

    private static String symbol(StackTraceElement frame) {
        String symbol = frame.getClassName() + "." + frame.getMethodName();
        return SYMBOL.matcher(symbol).matches() ? symbol : null;
    }
}
