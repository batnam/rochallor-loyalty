package io.github.batnam.loyalty.earning.caps;

import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZoneOffset;

/** The business calendar scopes the daily and monthly per-member cap counters. */
public enum CapWindow {
    DAY, MONTH, LIFE;

    public String keyFor(Instant at) {
        return keyFor(at, ZoneOffset.UTC);
    }

    public String keyFor(Instant at, ZoneId zone) {
        var day = at.atZone(zone).toLocalDate();
        return switch (this) {
            case DAY -> "DAY:" + day;
            case MONTH -> "MONTH:" + YearMonth.from(day);
            case LIFE -> "LIFE";
        };
    }

    public Instant expiresAt(Instant at) {
        return expiresAt(at, ZoneOffset.UTC);
    }

    /** Retain one complete extra period after the bucket closes. */
    public Instant expiresAt(Instant at, ZoneId zone) {
        var day = at.atZone(zone).toLocalDate();
        return switch (this) {
            case DAY -> day.plusDays(2).atStartOfDay(zone).toInstant();
            case MONTH -> day.withDayOfMonth(1).plusMonths(2).atStartOfDay(zone).toInstant();
            case LIFE -> null;
        };
    }
}
