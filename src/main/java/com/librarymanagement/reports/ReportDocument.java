package com.librarymanagement.reports;

import java.util.List;

/**
 * A finished report, ready to show or export: what the screen shows, the CSV holds and the PDF prints are all this
 * one object, so the three can never disagree. Every value is already formatted text.
 *
 * @param title     the report name
 * @param generated when it was generated, in the chosen date and time format
 * @param period    the selected date range, or "As of ..." for reports about right now
 * @param subject   what the report is about when that is one student, otherwise empty
 * @param note      an explanation shown under the table (for example a "top 50" limit), or empty
 */
public record ReportDocument(String title, String libraryName, String generated, String generatedBy, String period,
                             String subject, List<Column> columns, List<List<String>> rows, List<Stat> summary,
                             String note) {

    public enum Align { LEFT, RIGHT }

    /** @param weight the relative width of the column when printed */
    public record Column(String title, Align align, int weight) {
        public static Column text(String title, int weight) { return new Column(title, Align.LEFT, weight); }
        public static Column number(String title, int weight) { return new Column(title, Align.RIGHT, weight); }
    }

    /** One summary figure, such as "Overdue books: 12". */
    public record Stat(String label, String value) {}

    public int rowCount() {
        return rows.size();
    }
}
