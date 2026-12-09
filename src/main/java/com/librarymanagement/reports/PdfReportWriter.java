package com.librarymanagement.reports;

import com.lowagie.text.Document;
import com.lowagie.text.DocumentException;
import com.lowagie.text.Element;
import com.lowagie.text.Font;
import com.lowagie.text.Paragraph;
import com.lowagie.text.Phrase;
import com.lowagie.text.Rectangle;
import com.lowagie.text.pdf.BaseFont;
import com.lowagie.text.pdf.PdfContentByte;
import com.lowagie.text.pdf.PdfPCell;
import com.lowagie.text.pdf.PdfPTable;
import com.lowagie.text.pdf.PdfPageEventHelper;
import com.lowagie.text.pdf.PdfTemplate;
import com.lowagie.text.pdf.PdfWriter;

import java.awt.Color;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.nio.charset.CharsetEncoder;
import java.util.List;

/**
 * Prints a report as a PDF: a title block, the report details, summary figures and the table, with the table's
 * header repeated on every page and "Page x of y" in the footer. Pages are A4, turned sideways when the table has
 * many or wide columns.
 *
 * The built-in Helvetica font is used (nothing to install or embed), so only Western European letters can be
 * printed; any other character appears as "?" in the PDF. The CSV export keeps every character.
 */
public final class PdfReportWriter {

    private static final Color INK = new Color(0x1F2937);
    private static final Color MUTED = new Color(0x6B7280);
    private static final Color HEAD = new Color(0x1F3A5F);
    private static final Color ZEBRA = new Color(0xF3F4F6);
    private static final Color RULE = new Color(0xD1D5DB);
    private static final CharsetEncoder LATIN = Charset.forName("windows-1252").newEncoder();

    private static final int MARGIN = 36;
    private static final int SUMMARY_PER_ROW = 4;

    public void write(ReportDocument doc, OutputStream out) throws DocumentException, IOException {
        BaseFont regular = BaseFont.createFont(BaseFont.HELVETICA, BaseFont.WINANSI, BaseFont.NOT_EMBEDDED);
        BaseFont bold = BaseFont.createFont(BaseFont.HELVETICA_BOLD, BaseFont.WINANSI, BaseFont.NOT_EMBEDDED);

        int weight = doc.columns().stream().mapToInt(ReportDocument.Column::weight).sum();
        boolean landscape = doc.columns().size() >= 7 || weight > 75;
        Rectangle page = landscape ? com.lowagie.text.PageSize.A4.rotate() : com.lowagie.text.PageSize.A4;

        Document pdf = new Document(page, MARGIN, MARGIN, MARGIN, MARGIN + 14);
        PdfWriter writer = PdfWriter.getInstance(pdf, out);
        writer.setPageEvent(new Footer(regular, clean(doc.libraryName() + "  |  " + doc.title())));
        pdf.addTitle(clean(doc.title()));
        pdf.addAuthor(clean(doc.generatedBy()));
        pdf.addCreator("Library Management System");
        pdf.open();
        try {
            pdf.add(paragraph(doc.libraryName(), new Font(regular, 10, Font.NORMAL, MUTED), 2));
            pdf.add(paragraph(doc.title(), new Font(bold, 20, Font.NORMAL, INK), 8));
            pdf.add(details(doc, regular, bold));
            if (!doc.summary().isEmpty()) {
                pdf.add(spacer(10));
                pdf.add(summary(doc, regular, bold));
            }
            pdf.add(spacer(12));
            if (doc.rows().isEmpty()) {
                pdf.add(paragraph("No records match this report.", new Font(regular, 11, Font.NORMAL, MUTED), 6));
            } else {
                pdf.add(table(doc, regular, bold));
            }
            if (!doc.note().isBlank()) {
                pdf.add(spacer(8));
                pdf.add(paragraph(doc.note(), new Font(regular, 9, Font.ITALIC, MUTED), 0));
            }
        } finally {
            pdf.close();
        }
    }

    // ------------------------------------------------------------------ pieces

    private static PdfPTable details(ReportDocument doc, BaseFont regular, BaseFont bold) throws DocumentException {
        PdfPTable t = new PdfPTable(2);
        t.setWidthPercentage(100);
        t.setWidths(new float[]{18, 82});
        detail(t, "Generated", doc.generated(), regular, bold);
        detail(t, "Prepared by", doc.generatedBy(), regular, bold);
        if (!doc.period().isBlank()) detail(t, "Period", doc.period(), regular, bold);
        if (!doc.subject().isBlank()) detail(t, "Student", doc.subject(), regular, bold);
        return t;
    }

    private static void detail(PdfPTable t, String label, String value, BaseFont regular, BaseFont bold) {
        t.addCell(plain(label, new Font(bold, 9, Font.NORMAL, MUTED), Element.ALIGN_LEFT));
        t.addCell(plain(value, new Font(regular, 9, Font.NORMAL, INK), Element.ALIGN_LEFT));
    }

    private static PdfPTable summary(ReportDocument doc, BaseFont regular, BaseFont bold) throws DocumentException {
        List<ReportDocument.Stat> stats = doc.summary();
        int columns = Math.min(SUMMARY_PER_ROW, stats.size());
        PdfPTable t = new PdfPTable(columns);
        t.setWidthPercentage(100);
        for (ReportDocument.Stat s : stats) {
            PdfPCell cell = new PdfPCell();
            cell.setBorderColor(RULE);
            cell.setBackgroundColor(ZEBRA);
            cell.setPadding(7);
            cell.addElement(paragraph(s.label(), new Font(regular, 8, Font.NORMAL, MUTED), 2));
            cell.addElement(paragraph(s.value(), new Font(bold, 13, Font.NORMAL, INK), 0));
            t.addCell(cell);
        }
        // fill the last row so every box in it is drawn
        int rest = stats.size() % columns;
        if (rest != 0) {
            for (int i = rest; i < columns; i++) {
                PdfPCell empty = new PdfPCell(new Phrase(""));
                empty.setBorder(Rectangle.NO_BORDER);
                t.addCell(empty);
            }
        }
        return t;
    }

    private static PdfPTable table(ReportDocument doc, BaseFont regular, BaseFont bold) throws DocumentException {
        List<ReportDocument.Column> columns = doc.columns();
        PdfPTable t = new PdfPTable(columns.size());
        t.setWidthPercentage(100);
        float[] widths = new float[columns.size()];
        for (int i = 0; i < widths.length; i++) widths[i] = Math.max(1, columns.get(i).weight());
        t.setWidths(widths);
        t.setHeaderRows(1);

        Font head = new Font(bold, 8.5f, Font.NORMAL, Color.WHITE);
        for (ReportDocument.Column c : columns) {
            PdfPCell h = plain(c.title(), head, align(c));
            h.setBackgroundColor(HEAD);
            h.setPadding(5);
            t.addCell(h);
        }
        Font body = new Font(regular, 8.5f, Font.NORMAL, INK);
        boolean shaded = false;
        for (List<String> row : doc.rows()) {
            for (int i = 0; i < columns.size(); i++) {
                PdfPCell cell = plain(i < row.size() ? row.get(i) : "", body, align(columns.get(i)));
                cell.setPadding(4);
                cell.setBorderColor(RULE);
                cell.setBorderWidth(0.4f);
                if (shaded) cell.setBackgroundColor(ZEBRA);
                t.addCell(cell);
            }
            shaded = !shaded;
        }
        return t;
    }

    private static int align(ReportDocument.Column c) {
        return c.align() == ReportDocument.Align.RIGHT ? Element.ALIGN_RIGHT : Element.ALIGN_LEFT;
    }

    private static PdfPCell plain(String text, Font font, int alignment) {
        PdfPCell cell = new PdfPCell(new Phrase(clean(text), font));
        cell.setHorizontalAlignment(alignment);
        cell.setBorder(Rectangle.NO_BORDER);
        cell.setPadding(2);
        return cell;
    }

    private static Paragraph spacer(float height) {
        Paragraph p = new Paragraph(" ", new Font(Font.HELVETICA, 1));
        p.setSpacingAfter(height);
        return p;
    }

    private static Paragraph paragraph(String text, Font font, float spacingAfter) {
        Paragraph p = new Paragraph(clean(text), font);
        p.setSpacingAfter(spacingAfter);
        return p;
    }

    /** Keeps only what the standard font can print. */
    static String clean(String text) {
        if (text == null) return "";
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch == '\n' || ch == '\r' || ch == '\t') sb.append(' ');
            else if (ch < 0x20) continue;
            else sb.append(ch < 0x80 || LATIN.canEncode(ch) ? ch : '?');
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ footer

    /** "Library | Report" on the left and "Page x of y" on the right of every page. */
    private static final class Footer extends PdfPageEventHelper {
        private final BaseFont font;
        private final String left;
        private PdfTemplate total;

        Footer(BaseFont font, String left) {
            this.font = font;
            this.left = left;
        }

        @Override
        public void onOpenDocument(PdfWriter writer, Document document) {
            total = writer.getDirectContent().createTemplate(40, 12);
        }

        @Override
        public void onEndPage(PdfWriter writer, Document document) {
            PdfContentByte cb = writer.getDirectContent();
            float y = document.bottom() - 18;
            cb.setColorStroke(RULE);
            cb.setLineWidth(0.5f);
            cb.moveTo(document.left(), y + 11);
            cb.lineTo(document.right(), y + 11);
            cb.stroke();

            cb.beginText();
            cb.setFontAndSize(font, 8);
            cb.setColorFill(MUTED);
            cb.setTextMatrix(document.left(), y);
            cb.showText(left);
            cb.endText();

            String prefix = "Page " + writer.getPageNumber() + " of ";
            float prefixWidth = font.getWidthPoint(prefix, 8);
            float x = document.right() - prefixWidth - 14;
            cb.beginText();
            cb.setFontAndSize(font, 8);
            cb.setColorFill(MUTED);
            cb.setTextMatrix(x, y);
            cb.showText(prefix);
            cb.endText();
            cb.addTemplate(total, x + prefixWidth, y);
        }

        @Override
        public void onCloseDocument(PdfWriter writer, Document document) {
            total.beginText();
            total.setFontAndSize(font, 8);
            total.setColorFill(MUTED);
            total.setTextMatrix(0, 0);
            total.showText(String.valueOf(writer.getPageNumber() - 1));
            total.endText();
        }
    }
}
