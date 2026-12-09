package com.librarymanagement.reports;

import com.librarymanagement.reports.ReportDocument.Column;
import com.librarymanagement.reports.ReportDocument.Stat;
import com.lowagie.text.pdf.PdfReader;
import com.lowagie.text.pdf.parser.PdfTextExtractor;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PdfReportWriterTest {

    static final List<Column> TWO = List.of(Column.text("Student", 20), Column.number("Days", 8));

    static ReportDocument doc(List<Column> columns, List<List<String>> rows, String subject, String note) {
        return new ReportDocument("Overdue books", "School Library", "23 Nov 2026, 8:00 PM", "Lia Librarian",
                "As of 23 Nov 2026", subject, columns, rows, List.of(new Stat("Overdue books", String.valueOf(rows.size()))), note);
    }

    static byte[] write(ReportDocument d) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        new PdfReportWriter().write(d, out);
        return out.toByteArray();
    }

    static String text(byte[] pdf, int page) throws Exception {
        PdfReader reader = new PdfReader(pdf);
        try {
            return new PdfTextExtractor(reader).getTextFromPage(page);
        } finally {
            reader.close();
        }
    }

    static int pages(byte[] pdf) throws Exception {
        PdfReader reader = new PdfReader(pdf);
        try {
            return reader.getNumberOfPages();
        } finally {
            reader.close();
        }
    }

    @Test
    void aSmallReportIsOnePageWithTheTitleLibraryAndFooter() throws Exception {
        byte[] pdf = write(doc(TWO, List.of(List.of("Diaz, Ben M.", "13")), "", ""));
        assertEquals("%PDF", new String(pdf, 0, 4, StandardCharsets.US_ASCII));
        assertEquals(1, pages(pdf));
        String t = text(pdf, 1);
        assertTrue(t.contains("Overdue books"), t);
        assertTrue(t.contains("School Library"), t);
        assertTrue(t.contains("Diaz, Ben M."), t);
        assertTrue(t.contains("Lia Librarian"), t);
        assertTrue(t.contains("Page 1 of 1"), t);
    }

    @Test
    void anEmptyReportSaysSoInsteadOfPrintingAnEmptyTable() throws Exception {
        byte[] pdf = write(doc(TWO, List.of(), "", ""));
        assertEquals(1, pages(pdf));
        assertTrue(text(pdf, 1).contains("No records match this report."), text(pdf, 1));
    }

    @Test
    void longReportsRunOverSeveralPagesWithTheHeaderRepeatedAndPageNumbersRight() throws Exception {
        List<List<String>> rows = new ArrayList<>();
        for (int i = 1; i <= 200; i++) rows.add(List.of("Student number " + i, String.valueOf(i)));
        byte[] pdf = write(doc(TWO, rows, "", ""));
        int n = pages(pdf);
        assertTrue(n >= 4, "pages=" + n);
        for (int p = 2; p <= n; p++) {
            String t = text(pdf, p);
            assertTrue(t.contains("Student") && t.contains("Days"), "header missing on page " + p);
            assertTrue(t.contains("Page " + p + " of " + n), "footer on page " + p + ": " + t);
        }
        assertTrue(text(pdf, n).contains("Student number 200"));
    }

    @Test
    void wideReportsArePrintedLandscape() throws Exception {
        List<Column> wide = new ArrayList<>();
        for (int i = 1; i <= 8; i++) wide.add(Column.text("Col" + i, 10));
        byte[] pdf = write(doc(wide, List.of(List.of("a", "b", "c", "d", "e", "f", "g", "h")), "", ""));
        PdfReader reader = new PdfReader(pdf);
        try {
            assertTrue(reader.getPageSizeWithRotation(1).getWidth() > reader.getPageSizeWithRotation(1).getHeight());
        } finally {
            reader.close();
        }
        reader = new PdfReader(write(doc(TWO, List.of(), "", "")));
        try {
            assertTrue(reader.getPageSizeWithRotation(1).getWidth() < reader.getPageSizeWithRotation(1).getHeight());
        } finally {
            reader.close();
        }
    }

    @Test
    void studentAndNoteAreShownAndAccentsArePrinted() throws Exception {
        byte[] pdf = write(doc(TWO, List.of(List.of("Peña, José", "2")), "Peña, José (2026-00001)",
                "Contact details are not included."));
        String t = text(pdf, 1);
        assertTrue(t.contains("Peña, José (2026-00001)"), t);
        assertTrue(t.contains("Contact details are not included."), t);
    }

    @Test
    void charactersTheStandardFontCannotPrintBecomeQuestionMarks() {
        assertEquals("Ann", PdfReportWriter.clean("Ann"));
        assertEquals("Peña José", PdfReportWriter.clean("Peña José"));
        assertEquals("a?b", PdfReportWriter.clean("a☃b"));
        assertEquals("", PdfReportWriter.clean(null));
    }

    @Test
    void textWithUnprintableCharactersStillProducesAFile() throws Exception {
        byte[] pdf = write(doc(TWO, List.of(List.of("漢字 ☃", "1")), "", ""));
        assertEquals(1, pages(pdf));
    }
}
