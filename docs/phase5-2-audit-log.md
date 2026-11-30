# Phase 5.2 — Audit Logs

**Who:** administrators only (`AUDIT_VIEW`; the service checks it, the sidebar entry is just a convenience). Open **Audit Logs** in the sidebar (Administration section).

The audit log is a permanent, read-only record of who did what and when. The screen has **no edit or delete controls**, and the database itself refuses to update or delete a log row (triggers from the first migration), so even a bug cannot rewrite history. Entries never contain passwords or other secrets; each service writes only what it needs (IDs, names, old and new values of non-secret settings).

## The screen
| Part | What it does |
|---|---|
| Search | looks at the action (code and readable name, e.g. "renewed"), the record type and ID, the details, the old and new values, and the user's name and username |
| Category | Sign-in and accounts, Users and roles, Students, Books and copies, Borrowing and returns, Settings, Backup/reports/system |
| User | name or username of the person who did it |
| From / To | inclusive days, in the computer's own time zone (the same zone the Time column is shown in) |
| Sort | newest first (default), oldest first, user A–Z, action A–Z |
| Table | Time, User, Action, Category, Record, Details; 25 rows per page with the pager |
| View details | (or double-click a row) full time, user, category, action code, record, entry number, full details, and the before and after values when there are any |
| Export CSV | everything matching the current filters, up to 50,000 entries |

Search text is matched literally, so typing `%` or `_` finds those characters rather than acting as wildcards. Entries with no user (for example a failed sign-in with an unknown name) show **Not signed in**.

## CSV export
- UTF-8 with a byte-order mark so Excel shows names correctly; times are the stored UTC times (column "Time (UTC)").
- Cells that start with `=`, `+`, `-` or `@` get a leading apostrophe so they can never run as a spreadsheet formula.
- More than 50,000 matches: you are asked to narrow the filters. Nothing to export: you are told so and no file is created.
- The export itself is recorded as **AUDIT_EXPORTED** ("Exported the audit log", with the record count and the filters used). It is not part of the file it creates, but appears in the log afterwards.

## Files
- New: `services/AuditService`, `controllers/AuditLogPage`
- Changed: `database/repositories/AuditRepository` (`find`, `count`, query whitelist for sorting), `services/AuditActionLabels` (`AUDIT_EXPORTED`, `codesMatching`), `Main` (service and page registered), version 0.5.2.
- Tests: `AuditServiceTest` (20).

## Tests
Expected `mvn test` total: **263** (243 after 5.1, plus 20). They cover: only administrators can view or export; newest/oldest ordering; readable fields; "Not signed in"; search over details, record, user, action code and readable name; literal `%` and `_`; user filter; category filter (including that `LOGINX_TEST` is not counted as `LOGIN_...`); time-zone-exact date filtering (Asia/Manila day boundaries) and open-ended ranges; from-after-to refused; paging totals; the CSV (BOM, header, quoting, formula neutralising); the export being audited; empty and unwritable exports; and the database refusing to update or delete entries.

## Manual checklist
1. Sign in as administrator and open **Audit Logs**. You should see your own sign-in, and earlier activity (user, student, book, loan and settings changes).
2. Search `renewed`: renewal entries appear (if you renewed a loan in 5.1). Search part of a student's ID or a book title: entries mentioning them appear.
3. Pick a Category, then add a User and a date range: the list narrows each time. **Clear filters** resets everything.
4. Select a row and press **View details** (or double-click): a settings change shows its Before and After values.
5. Try to find any way to edit or delete an entry: there is none.
6. **Export CSV**, open it in Excel: columns are readable, names display correctly. A new entry "Exported the audit log" now appears at the top of the log.
7. Sign in as a librarian or assistant: **Audit Logs** is not in the sidebar.
