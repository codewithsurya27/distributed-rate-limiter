package dev.ratelimit.gateway;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.DoubleAdder;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.DoubleSupplier;
import java.util.function.LongSupplier;

/**
 * Counters, gauges and histograms rendered in the Prometheus text format, with no client library. Recording is
 * lock-free (LongAdder per series), so it adds almost nothing to the request path.
 */
public final class Metrics {

    /** Histogram buckets in seconds, from 0.25 ms to 10 s. */
    private static final double[] BUCKETS = {
            0.00025, 0.0005, 0.001, 0.0025, 0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1, 2.5, 5, 10};

    private final List<Family> families = new ArrayList<>();

    public Counter counter(String name, String help, String... labelNames) {
        Counter counter = new Counter(name, help, labelNames);
        families.add(counter);
        return counter;
    }

    public Histogram histogram(String name, String help, String... labelNames) {
        Histogram histogram = new Histogram(name, help, labelNames);
        families.add(histogram);
        return histogram;
    }

    /** A counter whose value is read from elsewhere when scraped, for totals another component already keeps. */
    public void counterFunction(String name, String help, LongSupplier value) {
        families.add(out -> {
            header(out, name, help, "counter");
            out.append(name).append(' ').append(value.getAsLong()).append('\n');
        });
    }

    public void gauge(String name, String help, DoubleSupplier value) {
        families.add(out -> {
            header(out, name, help, "gauge");
            out.append(name).append(' ').append(format(value.getAsDouble())).append('\n');
        });
    }

    /** The full exposition text for a scrape. */
    public String render() {
        StringBuilder out = new StringBuilder(4096);
        for (Family family : families) family.render(out);
        return out.toString();
    }

    private interface Family {
        void render(StringBuilder out);
    }

    public static final class Counter implements Family {
        private final String name;
        private final String help;
        private final String[] labelNames;
        private final Map<List<String>, LongAdder> series = new ConcurrentHashMap<>();

        private Counter(String name, String help, String[] labelNames) {
            this.name = name;
            this.help = help;
            this.labelNames = labelNames;
        }

        public void inc(String... labelValues) {
            series.computeIfAbsent(List.of(labelValues), k -> new LongAdder()).increment();
        }

        public long value(String... labelValues) {
            LongAdder adder = series.get(List.of(labelValues));
            return adder == null ? 0 : adder.sum();
        }

        @Override
        public void render(StringBuilder out) {
            header(out, name, help, "counter");
            series.forEach((labels, adder) ->
                    out.append(name).append(labels(labelNames, labels, null, null)).append(' ').append(adder.sum()).append('\n'));
        }
    }

    public static final class Histogram implements Family {
        private final String name;
        private final String help;
        private final String[] labelNames;
        private final Map<List<String>, Series> series = new ConcurrentHashMap<>();

        private static final class Series {
            final LongAdder[] buckets = new LongAdder[BUCKETS.length];
            final LongAdder count = new LongAdder();
            final DoubleAdder sum = new DoubleAdder();

            Series() {
                for (int i = 0; i < buckets.length; i++) buckets[i] = new LongAdder();
            }
        }

        private Histogram(String name, String help, String[] labelNames) {
            this.name = name;
            this.help = help;
            this.labelNames = labelNames;
        }

        public void observeNanos(long nanos, String... labelValues) {
            double seconds = nanos / 1e9;
            Series s = series.computeIfAbsent(List.of(labelValues), k -> new Series());
            for (int i = 0; i < BUCKETS.length; i++) {
                if (seconds <= BUCKETS[i]) {
                    s.buckets[i].increment();
                    break; // buckets are stored non-cumulative and summed on render
                }
            }
            s.count.increment();
            s.sum.add(seconds);
        }

        public long count(String... labelValues) {
            Series s = series.get(List.of(labelValues));
            return s == null ? 0 : s.count.sum();
        }

        @Override
        public void render(StringBuilder out) {
            header(out, name, help, "histogram");
            series.forEach((labels, s) -> {
                long cumulative = 0;
                for (int i = 0; i < BUCKETS.length; i++) {
                    cumulative += s.buckets[i].sum();
                    out.append(name).append("_bucket").append(labels(labelNames, labels, "le", format(BUCKETS[i])))
                            .append(' ').append(cumulative).append('\n');
                }
                long count = s.count.sum();
                out.append(name).append("_bucket").append(labels(labelNames, labels, "le", "+Inf")).append(' ').append(count).append('\n');
                out.append(name).append("_sum").append(labels(labelNames, labels, null, null)).append(' ').append(format(s.sum.sum())).append('\n');
                out.append(name).append("_count").append(labels(labelNames, labels, null, null)).append(' ').append(count).append('\n');
            });
        }
    }

    private static void header(StringBuilder out, String name, String help, String type) {
        out.append("# HELP ").append(name).append(' ').append(help).append('\n');
        out.append("# TYPE ").append(name).append(' ').append(type).append('\n');
    }

    private static String labels(String[] names, List<String> values, String extraName, String extraValue) {
        if (names.length == 0 && extraName == null) return "";
        StringBuilder sb = new StringBuilder("{");
        for (int i = 0; i < names.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(names[i]).append("=\"").append(escape(values.get(i))).append('"');
        }
        if (extraName != null) {
            if (names.length > 0) sb.append(',');
            sb.append(extraName).append("=\"").append(extraValue).append('"');
        }
        return sb.append('}').toString();
    }

    private static String escape(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
    }

    private static String format(double value) {
        if (value == Math.rint(value) && !Double.isInfinite(value) && Math.abs(value) < 1e15) {
            return Long.toString((long) value);
        }
        return Double.toString(value);
    }
}
