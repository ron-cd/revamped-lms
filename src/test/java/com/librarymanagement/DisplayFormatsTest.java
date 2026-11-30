package com.librarymanagement;

import com.librarymanagement.utils.DisplayFormats;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DisplayFormatsTest {

    @AfterEach
    void restoreDefaults() {
        DisplayFormats.configure(DisplayFormats.DEFAULT_DATE, DisplayFormats.DEFAULT_TIME);
    }

    @Test
    void defaultsKeepIsoDates() {
        assertEquals("2026-11-23", DisplayFormats.date("2026-11-23"));
        assertEquals("2026-11-23", DisplayFormats.date(LocalDate.of(2026, 11, 23)));
    }

    @Test
    void everyOfferedDatePatternFormatsCorrectly() {
        String[][] cases = {{"yyyy-MM-dd", "2026-11-03"}, {"dd/MM/yyyy", "03/11/2026"}, {"MM/dd/yyyy", "11/03/2026"},
                {"dd MMM yyyy", "03 Nov 2026"}, {"MMM d, yyyy", "Nov 3, 2026"}};
        for (String[] c : cases) {
            DisplayFormats.configure(c[0], DisplayFormats.DEFAULT_TIME);
            assertEquals(c[1], DisplayFormats.date("2026-11-03"), c[0]);
        }
        assertEquals(DisplayFormats.DATE_PATTERNS.size(), cases.length);
    }

    @Test
    void unknownOrNullPatternsFallBackToTheDefaults() {
        DisplayFormats.configure("dd/MM/yyyy", "hh:mm a");
        DisplayFormats.configure("not a pattern", null);
        assertEquals("2026-11-03", DisplayFormats.date("2026-11-03"));
        DisplayFormats.configure("yyyy/MM/dd", "'x'");
        assertEquals("2026-11-03", DisplayFormats.date("2026-11-03"), "only the offered patterns are accepted");
    }

    @Test
    void blankAndUnreadableValuesAreHandledGently() {
        assertEquals("", DisplayFormats.date((String) null));
        assertEquals("", DisplayFormats.date("  "));
        assertEquals("", DisplayFormats.date((LocalDate) null));
        assertEquals("garbage", DisplayFormats.date("garbage"));
        assertEquals("", DisplayFormats.dateTime(null));
        assertEquals("garbage", DisplayFormats.dateTime("garbage"));
    }

    @Test
    void timestampsAreShownInLocalTimeWithTheChosenFormats() {
        String utc = "2026-11-23T04:05:00Z";
        LocalDateTime local = LocalDateTime.ofInstant(Instant.parse(utc), ZoneId.systemDefault());
        DisplayFormats.configure("dd/MM/yyyy", "HH:mm");
        assertEquals(String.format("%02d/%02d/%d %02d:%02d", local.getDayOfMonth(), local.getMonthValue(), local.getYear(),
                local.getHour(), local.getMinute()), DisplayFormats.dateTime(utc));

        DisplayFormats.configure("yyyy-MM-dd", "hh:mm a");
        String shown = DisplayFormats.dateTime(utc);
        assertEquals(true, shown.endsWith("AM") || shown.endsWith("PM"), shown);
    }

    @Test
    void examplesUseASampleDate() {
        assertEquals("23/11/2026", DisplayFormats.example("dd/MM/yyyy"));
        assertEquals("02:05 PM", DisplayFormats.example("hh:mm a"));
        assertEquals("14:05", DisplayFormats.example("HH:mm"));
    }
}
