package com.crawler.executor;

import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.TimeZone;

/** Pure quota arithmetic; Android persistence uses the same production code. */
public final class RequestLimitMath {
    private static final Set<String> ZONES = new HashSet<>(Arrays.asList(TimeZone.getAvailableIDs()));
    private RequestLimitMath() {}
    public static String day(long timestamp, String zone) {
        if (!ZONES.contains(zone)) throw new IllegalArgumentException("无效的统计时区");
        SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd", Locale.ROOT);
        format.setTimeZone(TimeZone.getTimeZone(zone));
        return format.format(new Date(timestamp));
    }
    public static long[] advance(long used, long cycle, long cooldown, long requestLimit, long restSeconds, long eventTime) {
        long nextUsed = used == Long.MAX_VALUE ? used : used + 1;
        // The persisted deadline is fixed for this rest period. Requests which
        // actually occurred before it still count toward the day, but must not
        // build the next cycle or restart the rest when their outbox is replayed.
        if (requestLimit > 0 && restSeconds > 0 && cooldown > 0 && eventTime < cooldown)
            return new long[] {nextUsed, cycle, cooldown};
        long nextCycle = cycle == Long.MAX_VALUE ? cycle : cycle + 1;
        long nextCooldown = cooldown;
        // Keep the expired deadline as a boundary for delayed events, including
        // an old event received after the next cycle has already begun.
        if (requestLimit > 0 && restSeconds > 0 && nextCycle >= requestLimit) {
            nextCycle %= requestLimit;
            nextCooldown = eventTime + restSeconds * 1000L;
        }
        return new long[] {nextUsed, nextCycle, nextCooldown};
    }
    public static String reason(boolean enabled, boolean accountSelected, boolean meterReady,
                                long used, long dailyLimit, long cooldown, long now) {
        if (!enabled) return "";
        if (!accountSelected) return "ACCOUNT_REQUIRED";
        if (dailyLimit > 0 && used >= dailyLimit) return "DAILY_LIMIT";
        if (cooldown > now) return "COOLDOWN";
        return meterReady ? "" : "COUNTER_NOT_READY";
    }
}
