# Phase 4.6 — Return Book

Opens from **Circulation > Return Book**.

## What it does
- Lists every loan that has not been returned, **most overdue first**, with student ID and name, book, copy code, issue and due dates,
  and a status badge: `On loan` or `Overdue N days`.
- Search by student ID, student name (`Ana Reyes` or `Reyes, Ana`), book title, ISBN or copy code. **Overdue only** filter. Paging.
- Select a loan (double-click or **Return selected book**) to open the return dialog:
  - **Condition**: Good, Minor damage, Damaged, Lost.
  - **Return date**: today by default; can be set earlier (not before the issue date, never in the future) to record a late entry.
  - **Notes**: optional for Good; **required** (3+ characters) for Minor damage, Damaged and Lost.
  - A live hint says what will happen to the copy. For overdue loans the dialog states the days overdue and that there are no fines.

## What a return does (one database transaction, all or nothing)
| Condition | Loan item becomes | Copy becomes |
|---|---|---|
| Good | Returned | Available |
| Minor damage | Returned | Available (the note is kept on the return record) |
| Damaged | Returned | **Damaged**, or **Under maintenance** when setting `return.damaged_to_maintenance` is on |
| Lost | **Lost** | **Lost** |

A damaged or lost copy never becomes available automatically. A loan can only be returned **once** (the service refuses it, and the
database has a unique return per loan item plus a trigger that requires the loan to be active). Returning a loan frees the student's
borrowing limit and, for an overdue loan, lifts the overdue block.

Late returns are recorded as late (days late go to the audit log and the on-screen message). **There are no fines.**

## Audit
`LOAN_RETURNED` (Good, Minor damage, Damaged) and `LOAN_MARKED_LOST`, with student ID, copy code, condition, resulting copy status and days late.
No contact details.

## Permissions
Administrator, Librarian and Assistant can return books (`CIRCULATION_RETURN`); the service refuses anyone else.

## Not in this step
- Returning from the student's profile or a "return all of this student's books" shortcut.
- Reversing a mistaken return: that is the admin-only transaction correction in **Transaction History** (next step).
- A "book returned" notification (Phase 5).
- Minor damage is recorded on the return record only; the copy's own notes are not changed. Staff can edit them in the book's copy list.

## Files
- `services/CirculationService` (`activeLoans`, `returnLoan`), `database/repositories/CirculationRepository`
- `controllers/ReturnPage`
- Tests: `ReturnServiceTest` (18)

## Verification status
Compiled and run by you on Windows: *pending*. In the build workspace the service and repository compile against the JDK, and the
return SQL order (return -> loan item -> copy) for every condition, plus the duplicate-return block, was replayed against the schema.
The screen and the JUnit tests have not been compiled here.

## Manual check list
1. Issue two or three books (Circulation > Issue Book). Open Return Book: they are listed with `On loan`.
2. Return one as **Good**: it disappears from the list; in Book Catalog the copy is Available again.
3. Return one as **Damaged** without a note: refused. Add a note: the copy shows **Damaged** and cannot be issued.
4. Return one as **Lost** with a note: the copy shows **Lost**; the student's profile history shows the loan as Lost.
5. To see overdue behaviour, change a loan's due date in the database to a past date (or wait). The row shows `Overdue N days`, the
   **Overdue only** filter finds it, and the student cannot borrow until it is returned.
6. Try the search box with a student ID, a name, a title and a copy code.
7. Sign in as an Assistant: returning books works.
