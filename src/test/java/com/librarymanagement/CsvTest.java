package com.librarymanagement;

import com.librarymanagement.utils.Csv;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class CsvTest {

    @Test
    void plainTextIsUnchanged() {
        assertEquals("Hello world", Csv.cell("Hello world"));
        assertEquals("", Csv.cell(null));
        assertEquals("", Csv.cell(""));
        assertEquals("2026-11-23", Csv.cell("2026-11-23"));
    }

    @Test
    void commasQuotesAndLineBreaksAreQuoted() {
        assertEquals("\"a,b\"", Csv.cell("a,b"));
        assertEquals("\"say \"\"hi\"\"\"", Csv.cell("say \"hi\""));
        assertEquals("\"line1\nline2\"", Csv.cell("line1\nline2"));
        assertEquals("\" padded \"", Csv.cell(" padded "));
    }

    @Test
    void formulaStartsAreNeutralised() {
        assertEquals("'=1+1", Csv.cell("=1+1"));
        assertEquals("'+cmd", Csv.cell("+cmd"));
        assertEquals("'-5", Csv.cell("-5"));
        assertEquals("'@SUM(A1)", Csv.cell("@SUM(A1)"));
        assertEquals("\"'=a,b\"", Csv.cell("=a,b"));
    }

    @Test
    void rowJoinsCellsAndEndsWithCrlf() {
        assertEquals("a,\"b,c\",,d\r\n", Csv.row(Arrays.asList("a", "b,c", null, "d")));
        assertEquals("\r\n", Csv.row(List.of()));
    }
}
