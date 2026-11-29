# Phase 4.7 — Transaction History

Opens from **Circulation > Transaction History**.

## What it shows
One row per borrowed book (a loan). Columns: Transaction (`T000123`), Student ID, Student, Book, Copy (`B000045-01`, which also
identifies the book), Issued, Due, Returned, Status, Condition, Processed by.

- **Status**: On loan, Overdue N days, Returned, Lost, Reversed. A loan is overdue only after its due date (due today is still on loan).
- **Processed by**: the person who took the book back, or the person who issued it if it is still out. The details dialog shows both.
- Double-click a row or press **View details** for everything, including the copy's current status, return notes, days late and any corrections.

## Search, filters, sorting, paging
- **Search**: transaction number (`T000123`, `t123` or `123`), student ID or name, book title, ISBN, copy code, or staff name.
- **Status**, **From / To** (inclusive, by issue date), **Student** (ID or name) and **Book** (title, ISBN or copy code) filters. They combine.
- **Sort** (done in the database, so it applies to all pages): newest, oldest, due date earliest/latest, student A-Z, book A-Z, recently returned.
- 20 rows per page. `%` and `_` typed in a search match literally.

## Who sees what (enforced in the service)
| Role | Sees |
|---|---|
| Administrator, Librarian | every transaction (`TRANSACTION_VIEW_ALL`) |
| Assistant | only loans they issued or took back (`TRANSACTION_VIEW_OWN`); opening anyone else's loan is refused |
| Anyone else | nothing |

## Export
**Export CSV** writes every record matching the current filters (and that the viewer may see) to a file you choose. UTF-8 with a byte
order mark so Excel shows names correctly; text starting with `= + - @` gets a leading apostrophe so it can never run as a formula.
Up to 50,000 records per file. Each export is audited (`TRANSACTIONS_EXPORTED`, record count and filter, no file contents).
PDF export and report pages belong to Phase 5 (Reports).

## Correcting a mistake: Reverse loan (Administrator only)
For a loan recorded by mistake (wrong student, entered twice). Nothing is deleted.
- A reason of 3 to 255 characters is required.
- The loan item becomes **Reversed** and stays in the history. A row in `transaction_corrections` keeps who, when, the reason and the
  before/after values; the audit log gets `TRANSACTION_REVERSED`.
- **Loan still open**: the copy becomes Available again (borrowing limits and the overdue block are recalculated automatically).
- **Loan already returned or lost**: the copy is left exactly as it is, because the book physically came back (or was lost). If its
  status is wrong, change it in Books.
- A loan can be reversed once, and a reversed loan can no longer be returned. Reversed loans are hidden from the student's own loan list but
  always visible here (filter **Reversed**).
- The database refuses deleting or editing history and correction rows.

## Not in this step
- Correcting a return's condition or date without voiding the whole loan (only reversal is offered). Say if you want it.
- Sorting by clicking column headers: with paged data a header click would only sort the visible page, so sorting is the **Sort** dropdown.
- PDF export, printing, and charts (Phase 5).
- The transaction header's `OPEN/CLOSED` column is not used; status is per book.

## Files
- `services/TransactionService`, `database/repositories/TransactionRepository`, `utils/Csv`
- `controllers/HistoryPage`; wired in `Main` (`Page.HISTORY`)
- `CirculationService` returns a clearer message for a reversed loan.
- Tests: `TransactionServiceTest` (24), `CsvTest` (4)

## Verification status
Compiled and run by you on Windows: *pending*. In the build workspace the service, repository and CSV helper compile against the JDK; the
history SQL (taken from the repository source), every filter, scope and sort, the reversal order and the delete/edit blocks were replayed
against the schema (all passed); the CSV and JSON helpers were run directly. The screen and the JUnit tests have not been run here.

## Manual check list
1. Issue a few books and return one. Open Transaction History: they appear, newest first, with the right status.
2. Try search (student ID, name, title, copy code, `T000001`), each status, a date range, the Student and Book boxes, and the Sort list.
   **Clear filters** resets everything.
3. Double-click a row: details show both staff names, copy status and notes.
4. **Export CSV**, open in Excel: names show correctly and the filter you set is respected.
5. As Administrator, select an open loan > **Reverse loan** with no reason: refused. With a reason: status Reversed, the copy is Available
   in Books, and the student can borrow again. Open the details: the correction is listed. Reversing it again is not offered.
6. Reverse a returned loan: the copy status does not change.
7. Sign in as Librarian: no Reverse button. As Assistant: only your own transactions appear, plus a note saying so.
