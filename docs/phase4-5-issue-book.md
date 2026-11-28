# Phase 4.5 — Borrowing: Issue Book

Opens from **Circulation > Issue Book**. Returns come next (Return Book still shows "Coming soon").

## The wizard
1. **Student**: search by student ID or name (first 10 matches). Selecting a student shows ID, name, program/strand,
   grade and section, status, how many books they hold (e.g. `1 of 3`), overdue books, and, in red, any reason they
   cannot borrow. *Next* stays disabled until the student is eligible.
2. **Books**: search by title, author, ISBN or copy code. Only books with an available copy (and not archived) are listed.
   Pick a book, pick one of its available copies, and **Add copy** (or double-click). You can add several copies up to the
   student's remaining allowance; **Remove** takes one back out.
3. **Details**: the issue date is today (fixed). Choose the due date; it starts at the default loan period and can be
   moved within the allowed range (days outside it are greyed out in the calendar).
4. **Confirm**: review student, dates and copies, then **Confirm and issue**. A receipt shows the transaction number and
   due dates, with **Issue another book**.

## Rules (all in `CirculationService`; the screen only collects choices)
Checked in this order, all inside one database transaction, so a failure changes nothing:
1. Student exists and is **active**.
2. **Borrowing limit** (`loan.max_active`, default 3): current loans + requested copies must not exceed it.
3. **Overdue block** (`loan.block_when_overdue`, default on): a student with an overdue book cannot borrow more.
4. **Due date** must be after today and at most `loan.max_days` ahead (default 60; falls back to 60 if the setting
   does not exist yet). The default suggestion is `loan.default_days` (14).
5. Every copy exists, has status **Available**, and belongs to a book that is **not archived**.
Then it inserts one `transactions` row, one `transaction_items` row per copy, marks each copy Borrowed, and writes a
`LOAN_ISSUED` audit entry (student ID, copy codes, due date; no contact details).

The database is a second line of defence: it refuses a copy with an active loan, an inactive student, and a Borrowed
status without a loan.

No fines of any kind: overdue only blocks borrowing (when the setting is on) and is flagged.

## Permissions
Administrator, Librarian and Assistant can all issue books (`CIRCULATION_ISSUE`); the service refuses anyone else.
The student search needs student-view and the book search needs book-view, which all three roles have.

## Not in this step
- **Notifications** ("book issued" etc.) arrive with the notification centre in Phase 5.
- The settings screen for `loan.*` values is Phase 5. Until then change them in the `system_settings` table.
  `loan.max_days` is not seeded; the code default (60) applies until the settings screen adds it.

## Files
- `services/CirculationService` (policy, eligibility, issue), `database/repositories/CirculationRepository`
- `controllers/IssuePage` (the wizard), `validation/StudentRules.displayName` (shared name formatting)
- CSS: step bar styles in `theme.css`
- Tests: `CirculationServiceTest` (23)

## Verification status
Compiled and run by you on Windows: *pending*. In the build workspace the service and repository compile against the JDK
and the SQL order (loan item first, then Borrowed) was replayed against the schema. The wizard screen and the JUnit
tests have not been compiled here.

## Manual check list
1. Make sure you have a few students and books with copies. Circulation > Issue Book.
2. Search a student; the info card shows `0 of 3`. Pick a **deactivated** student: red "inactive" message, Next disabled.
3. Choose an active student, Next. Search a book, pick it, add a copy. Add two more copies (the fourth is refused: limit).
4. Next: the due date defaults to 14 days out; days past 60 are greyed out. Next, then Confirm and issue.
5. The receipt appears. Book Catalog now shows those copies as Borrowed (`1 of 2 available`, with the student's name in the
   book's copies list). Students > profile shows current loans.
6. Issue another book to the same student until the limit is reached. Try the same copy again: it no longer appears.
7. Sign in as an Assistant and issue a book: it works.
