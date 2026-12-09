package com.librarymanagement.reports;

import com.librarymanagement.reports.ReportDocument.Column;
import com.librarymanagement.reports.ReportDocument.Stat;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CsvReportWriterTest {

    static ReportDocument doc(String period, String subject, List<List<String>> rows, List<Stat> summary, String note) {
        return new ReportDocument("Overdue books", "School Library", "23 Nov 2026, 8:00 PM", "Lia Librarian", period,
                subject, List.of(Column.text("Student", 10), Column.number("Days", 5)), rows, summary, note);
    }

    static String write(ReportDocument d) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        new CsvReportWriter().write(d, out);
        byte[] bytes = out.toByteArray();
        assertEquals(0xEF, bytes[0] & 0xFF);
        assertEquals(0xBB, bytes[1] & 0xFF);
        assertEquals(0xBF, bytes[2] & 0xFF);
        return new String(bytes, 3, bytes.length - 3, StandardCharsets.UTF_8);
    }

    @Test
    void layoutIsDetailsThenSummaryThenTable() throws Exception {
        String csv = write(doc("As of 23 Nov 2026", "", List.of(List.of("Diaz, Ben M.", "13")),
                List.of(new Stat("Overdue books", "1")), "No fines are calculated."));
        assertEquals(String.join("\r\n",
                "Report,Overdue books",
                "Library,School Library",
                "Generated,\"23 Nov 2026, 8:00 PM\"",
                "Prepared by,Lia Librarian",
                "Period,As of 23 Nov 2026",
                "",
                "Summary",
                "Overdue books,1",
                "",
                "Student,Days",
                "\"Diaz, Ben M.\",13",
                "",
                "No fines are calculated.",
                ""), csv);
    }

    @Test
    void emptyPartsAreLeftOutAndAnEmptyReportStillHasItsHeader() throws Exception {
        String csv = write(doc("", "", List.of(), List.of(), ""));
        assertFalse(csv.contains("Period"));
        assertFalse(csv.contains("Summary"));
        assertTrue(csv.endsWith("\r\nStudent,Days\r\n"), csv);
    }

    @Test
    void studentReportsNameTheStudent() throws Exception {
        String csv = write(doc("1 Nov 2026 to 30 Nov 2026", "Cruz, Ann M. (2026-00001)", List.of(), List.of(), ""));
        assertTrue(csv.contains("Student,\"Cruz, Ann M. (2026-00001)\"\r\n"), csv);
    }

    @Test
    void everyLineEndsWithCrLf() throws Exception {
        String csv = write(doc("", "", List.of(List.of("a", "1"), List.of("b", "2")), List.of(new Stat("X", "2")), ""));
        assertFalse(csv.replace("\r\n", "").contains("\n"));
        assertFalse(csv.replace("\r\n", "").contains("\r"));
        assertTrue(csv.endsWith("\r\n"));
    }

    @Test
    void textThatLooksLikeAFormulaIsNeutralisedAndAccentsSurvive() throws Exception {
        String csv = write(doc("", "", List.of(List.of("=HYPERLINK(\"http://x\")", "1"), List.of("+cmd", "2"),
                List.of("Peña, José", "3")), List.of(), ""));
        assertTrue(csv.contains("'=HYPERLINK"), csv);
        assertFalse(csv.contains("\r\n=HYPERLINK"));
        assertTrue(csv.contains("'+cmd"), csv);
        assertTrue(csv.contains("\"Peña, José\""), csv);
    }

    @Test
    void embeddedQuotesAndLineBreaksAreQuoted() throws Exception {
        String csv = write(doc("", "", List.of(List.of("say \"hi\"\nthere", "1")), List.of(), ""));
        assertTrue(csv.contains("\"say \"\"hi\"\"\nthere\",1\r\n"), csv);
    }
}
