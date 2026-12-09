# Phase 5.5 — Reports (PDF and CSV)

Version 0.5.5. Open **Reports and Analytics** in the sidebar (administrators and librarians; assistants do not have
this permission), or use **Generate Report** on the Dashboard.

## How it works
1. Choose a **Report type** (group), then the **Report**.
2. Reports about a period show **From** and **To** dates with quick buttons (This month, Last 30 days, This year).
   A report about one student shows **Choose student...** (a searchable list).
3. Choose **Generate report**. The result appears on screen with summary figures and a paged table (25 rows a page).
4. Choose **Save as PDF...** or **Save as CSV...**. The file is exactly what is on screen (all rows, not just the
   page you are looking at).

Everything comes from the local database; nothing is sent anywhere. No fines are calculated: overdue is reported
only as days.

## The 17 reports

| Group | Report | Needs | What it lists |
|---|---|---|---|
| Inventory | Complete book inventory | - | Every title with copies, available, borrowed, damaged, lost, maintenance, active/archived |
| Inventory | Available books | - | Every copy that can be borrowed today |
| Inventory | Borrowed books | - | Every copy on loan, the student, issue and due dates, overdue or not |
| Inventory | Damaged books | - | Copies currently marked damaged |
| Inventory | Lost books | - | Copies currently marked lost |
| Inventory | Inventory by category | - | Titles and copies per category (archived books not counted) |
| Circulation | Daily circulation | period (max 366 days) | Loans, books issued, returned, lost for every day, including quiet days |
| Circulation | Monthly circulation | period | Borrowers, books issued, returned, lost for every month |
| Circulation | Returned books | period | Each return with days late and condition |
| Circulation | Most borrowed books | period | Top 50 titles |
| Circulation | Least borrowed books | period | 50 titles with the fewest loans; never-borrowed titles first |
| Students | Registered students | - | Everyone with grade, section, status, registration date (no contact details) |
| Students | Student borrowing history | period + student | Every book that student borrowed, with status and condition |
| Students | Most active borrowers | period | Top 50 students by books borrowed |
| Students | Students with overdue books | - | Students with at least one overdue book (also listed under Overdue) |
| Overdue | Overdue books | - | Every overdue book with days overdue |
| Overdue | Overdue duration summary | - | Overdue books and students in the bands 1-7, 8-14, 15-30, 31-60, 60+ days |

Rules that apply everywhere:
- A loan that an administrator **reversed** (entered by mistake) never counts as borrowing.
- Dates of issue, due and return are the days printed on the loan; "today" is the computer's local date.
- Reports that describe the library right now say "As of <date>".

## Saving
- **PDF**: A4 (turned sideways when the table is wide), title, library name, who generated it and when, period,
  summary boxes, table with the header repeated on every page, and "Page x of y" in the footer.
- **CSV**: opens in Excel with accents intact (UTF-8 with byte-order mark). The first lines hold the report details,
  then the summary, then a blank line, then the table. Text that starts with `=`, `+`, `-` or `@` is prefixed with `'`
  so a spreadsheet can never run it as a formula (the same protection as the other exports).
- The file is written completely before it replaces anything, so a failed save never leaves a broken file. If the
  file name has no `.pdf`/`.csv` ending it is added.
- Default file name: `overdue-books-20261205-190000.pdf`.

**PDF font limit:** PDFs use the built-in Helvetica font, so only Western European letters print (accents such as
é, ñ, ü are fine). Any other character, for example Chinese or emoji, appears as `?` in the PDF. The CSV keeps every
character.

## Report folder (System Settings → Reports)
The save dialog starts in the folder chosen here, otherwise in
`%LOCALAPPDATA%\LibraryManagementSystem\reports`. It is only a starting point; you can choose another folder every
time. A folder that no longer exists is ignored and the default is used. The path must be a full path to an
existing, writable folder.

## Limits (to keep the app responsive)
- A report with more than 50,000 rows is refused with a message to choose a shorter period.
- The period can be at most 10 years; the daily report at most 366 days (use the monthly report for longer).
- "Most/least" lists show 50 entries and say so under the table.

## Audit log
Every report generated (`REPORT_GENERATED`) and every file saved (`REPORT_EXPORTED`) is recorded with the report
name, period and row count. Reports are not stored in the audit log, and no passwords or secrets appear in it.

## Files added or changed
- `pom.xml` — OpenPDF 2.0.3 dependency (downloaded by Maven on the first build); version 0.5.5
- `reports/ReportDocument`, `CsvReportWriter`, `PdfReportWriter`
- `database/repositories/ReportRepository` — read-only queries (SQL stays here)
- `services/ReportType`, `ReportService`; `SettingsService` (`reports.directory`); `AuditActionLabels`
- `controllers/ReportsPage`, `DashboardPage` (Generate Report), `SettingsPage` (Reports section); `Main` wiring

## Tests (43 new, 363 in total)
- `ReportServiceTest` (27): a hand-checkable library of 3 students and 5 titles; every report's rows and summary,
  reversed loans excluded, permissions (assistant denied, librarian allowed), range/student validation, the daily
  limit, library name, audit entries, CSV/PDF export, extension and replace behaviour, failed save, file names, report
  folder fallback.
- `CsvReportWriterTest` (6) and `PdfReportWriterTest` (7): layout, quoting, formula protection, accents, empty report,
  multiple pages with repeated header and correct "Page x of y", landscape, unprintable characters.
- `SettingsServiceTest` (+3): report folder saved, cleared, rejected when invalid; older constructor keeps it blank.

## Manual checklist (on your PC)
1. `mvn clean test` — all 363 pass. `mvn clean javafx:run` (the first build downloads OpenPDF).
2. Sign in as admin. Dashboard shows **Generate Report**; click it, it opens Reports.
3. Add a few books and students, issue and return some books (one late, one damaged, one lost).
4. For each of the 17 reports: Generate, check the summary and rows against Transaction History.
5. Save as PDF and CSV; open both. PDF: header repeats, "Page x of y". CSV in Excel: accents correct, no formulas.
6. Student history: choose a student with the picker; search by name and by ID.
7. System Settings → Reports: choose a folder, save; the save dialog now starts there. Delete the folder; the dialog
   starts in the default folder again.
8. Sign in as an assistant: no Reports page and no Generate Report button.
9. Audit Log shows "Generated a report" and "Exported a report".

## Honest limits
- In my build environment I could not run JavaFX or the SQLite driver. I ran for real: the CSV and PDF writers
  (13 tests, PDFs generated and read back), and all 19 report queries against real SQLite using this project's
  migrations and the same data as the service tests. The service/settings tests and the Reports screen are compiled
  or reviewed but are first run on your PC.
- If Maven reports stale classes, run `mvn clean` first.
