package com.librarymanagement.utils;

import java.util.List;

/**
 * Minimal CSV writing for exports (RFC 4180 quoting, CRLF line ends).
 * Cells that a spreadsheet would treat as a formula (starting with = + - @) get a leading apostrophe,
 * so exported text can never run as a formula when the file is opened in Excel.
 */
public final class Csv {

    private Csv() {}

    /** One escaped cell. null becomes empty. */
    public static String cell(String value) {
        if (value == null || value.isEmpty()) return "";
        String v = value;
        char first = v.charAt(0);
        if (first == '=' || first == '+' || first == '-' || first == '@' || first == '\t' || first == '\r') {
            v = "'" + v;
        }
        boolean quote = v.indexOf(',') >= 0 || v.indexOf('"') >= 0 || v.indexOf('\n') >= 0 || v.indexOf('\r') >= 0
                || v.startsWith(" ") || v.endsWith(" ");
        if (!quote) return v;
        return "\"" + v.replace("\"", "\"\"") + "\"";
    }

    /** One line including the trailing CRLF. */
    public static String row(List<String> cells) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < cells.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(cell(cells.get(i)));
        }
        return sb.append("\r\n").toString();
    }
}
