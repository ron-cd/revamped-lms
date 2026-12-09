package com.librarymanagement.reports;

import com.librarymanagement.utils.Csv;

import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Writes a report as CSV that opens correctly in Excel: UTF-8 with a byte-order mark (so accents survive). Quoting,
 * CRLF line ends and the protection against spreadsheet formulas come from the shared {@link Csv} helper that the
 * other exports use. The file starts with the report details and summary, then a blank line, then the table.
 */
public final class CsvReportWriter {

    private static final String EOL = "\r\n";

    public void write(ReportDocument doc, OutputStream out) throws IOException {
        Writer w = new OutputStreamWriter(out, StandardCharsets.UTF_8);
        w.write('﻿');
        w.write(Csv.row(List.of("Report", doc.title())));
        w.write(Csv.row(List.of("Library", doc.libraryName())));
        w.write(Csv.row(List.of("Generated", doc.generated())));
        w.write(Csv.row(List.of("Prepared by", doc.generatedBy())));
        if (!doc.period().isBlank()) w.write(Csv.row(List.of("Period", doc.period())));
        if (!doc.subject().isBlank()) w.write(Csv.row(List.of("Student", doc.subject())));
        if (!doc.summary().isEmpty()) {
            w.write(EOL);
            w.write(Csv.row(List.of("Summary")));
            for (ReportDocument.Stat s : doc.summary()) w.write(Csv.row(List.of(s.label(), s.value())));
        }
        w.write(EOL);
        w.write(Csv.row(doc.columns().stream().map(ReportDocument.Column::title).toList()));
        for (List<String> row : doc.rows()) w.write(Csv.row(row));
        if (!doc.note().isBlank()) {
            w.write(EOL);
            w.write(Csv.row(List.of(doc.note())));
        }
        w.flush();
    }
}
