package dev.ratelimit.core;

/** Wall-clock milliseconds. Replaceable in tests so time-based behaviour is checked without sleeping. */
@FunctionalInterface
public interface TimeSource {

    long currentTimeMillis();

    static TimeSource system() {
        return System::currentTimeMillis;
    }
}
