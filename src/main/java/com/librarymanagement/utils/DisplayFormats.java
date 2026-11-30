package com.librarymanagement.utils;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;

/**
 * How dates and times are shown to people (the "Date format" and "Time format" settings). Stored data always stays in
 * ISO form (2026-11-23, UTC timestamps); only what is displayed changes. Set once at start-up and again whenever the
 * settings are saved.
 */
public final class DisplayFormats {

    public static final String DEFAULT_DATE = "yyyy-MM-dd";
    public static final String DEFAULT_TIME = "HH:mm";

    /** The date patterns an administrator can choose from. */
    public static final List<String> DATE_PATTERNS = List.of("yyyy-MM-dd", "dd/MM/yyyy", "MM/dd/yyyy", "dd MMM yyyy", "MMM d, yyyy");
    /** The time patterns an administrator can choose from. */
    public static final List<String> TIME_PATTERNS = List.of("HH:mm", "hh:mm a");

    private static volatile DateTimeFormatter date = DateTimeFormatter.ofPattern(DEFAULT_DATE, Locale.ENGLISH);
    private static volatile DateTimeFormatter time = DateTimeFormatter.ofPattern(DEFAULT_TIME, Locale.ENGLISH);

    private DisplayFormats() {}

    /** Unknown or invalid patterns fall back to the defaults, so a bad setting can never break a screen. */
    public static void configure(String datePattern, String timePattern) {
        date = formatter(DATE_PATTERNS, datePattern, DEFAULT_DATE);
        time = formatter(TIME_PATTERNS, timePattern, DEFAULT_TIME);
    }

    /** An example of a pattern for the settings screen, e.g. "23/11/2026". */
    public static String example(String pattern) {
        try {
            return DateTimeFormatter.ofPattern(pattern, Locale.ENGLISH)
                    .format(LocalDateTime.of(2026, 11, 23, 14, 5));
        } catch (RuntimeException e) {
            return pattern;
        }
    }

    /** An ISO date ("2026-11-23") in the chosen format. Blank stays blank; anything unreadable is returned unchanged. */
    public static String date(String isoDate) {
        if (isoDate == null || isoDate.isBlank()) return "";
        try {
            return date.format(LocalDate.parse(isoDate.trim()));
        } catch (RuntimeException e) {
            return isoDate;
        }
    }

    public static String date(LocalDate value) {
        return value == null ? "" : date.format(value);
    }

    /** A stored UTC timestamp shown in local time, date and time in the chosen formats. */
    public static String dateTime(String utcIso) {
        if (utcIso == null || utcIso.isBlank()) return "";
        try {
            LocalDateTime local = LocalDateTime.ofInstant(Instant.parse(utcIso.trim()), ZoneId.systemDefault());
            return date.format(local) + " " + time.format(local);
        } catch (RuntimeException e) {
            return utcIso;
        }
    }

    private static DateTimeFormatter formatter(List<String> allowed, String pattern, String fallback) {
        String chosen = pattern != null && allowed.contains(pattern.trim()) ? pattern.trim() : fallback;
        return DateTimeFormatter.ofPattern(chosen, Locale.ENGLISH);
    }
}
