# Phase 5.1 — System Settings (with loan renewals)

**Who:** administrators only (`SETTINGS_MANAGE`). Open **System Settings** in the sidebar. Changes apply when you press **Save**; **Discard** reloads the saved values. Everything is validated in `SettingsService`, so the rules hold no matter which screen calls it.

## Settings on this screen
| Section | Setting | Allowed values | Default |
|---|---|---|---|
| Library | Library name | 1–100 characters; shown at the top of the sidebar straight after saving | School Library |
| Library | About the library | up to 500 characters (free text) | empty |
| Borrowing rules | Maximum books per student | 1–20 | 3 |
| Borrowing rules | Default borrowing period (days) | 1–180 | 14 |
| Borrowing rules | Longest borrowing period (days) | 1–365, not less than the default period | 60 |
| Borrowing rules | Allow students to renew a loan | on/off | off |
| Borrowing rules | Maximum renewals per loan | 1–5 | 1 |
| Borrowing rules | Students with overdue books cannot borrow more | on/off | on |
| Borrowing rules | Damaged returns go to "Under maintenance" | on/off | off |
| Student IDs | Student ID format | must parse, e.g. `{YEAR}-{SEQ:5}` | `{YEAR}-{SEQ:5}` |
| Sign-in and sessions | Session timeout (minutes) | 1–480 | 15 |
| Sign-in and sessions | Failed attempts before lockout | 3–20 | 5 |
| Sign-in and sessions | Lockout duration (minutes) | 1–1440 | 15 |
| Display | Date format | yyyy-MM-dd, dd/MM/yyyy, MM/dd/yyyy, dd MMM yyyy, MMM d, yyyy | yyyy-MM-dd |
| Display | Time format | HH:mm, hh:mm a | HH:mm |

All problems are listed together in a banner at the top; nothing is saved until every value is valid.

Notes:
- **Timeout** applies from the next sign-in (the current session keeps its own value).
- **Student ID format** only affects students registered afterwards; existing IDs never change.
- Backup, notification and report settings are added to this same screen by their own steps (5.3–5.5).
- Dates are *stored* as ISO text (`2026-11-23`) and only *shown* in the chosen format. Changing the format changes no data.

## Audit
Each changed setting writes one `SETTING_CHANGED` audit entry (setting key, old value, new value). Unchanged settings write nothing. No secrets are involved.

## Loan renewals (new)
**Renew loan** is on the Return Book screen (button next to Return). It is disabled, with a tooltip explaining why, when the loan cannot be renewed.

Rules (all in `CirculationService.renew`):
1. Needs `CIRCULATION_RETURN` (administrator, librarian and assistant roles all have it).
2. Renewals must be switched on in settings (off by default).
3. The student must be active.
4. The loan must not be overdue (due today is fine). Overdue books are returned, not renewed.
5. The renewal limit must not be used up.
6. New due date = current due date + default loan period, but never later than issue date + longest allowed loan. If that gives no extra time, the renewal is refused ("longest allowed period").
7. Reversed or returned loans cannot be renewed.

Each renewal increments `renewal_count`, writes a `LOAN_RENEWED` audit entry (old and new due date, "renewal X of Y") and shows a confirmation with the new due date. There is no fee of any kind.

## Files
- New: `services/SettingsService`, `controllers/SettingsPage`, `utils/DisplayFormats`
- Changed: `SettingsRepository` (`all`, `set`), `CirculationRepository` (renewal columns, `renewLoan`), `CirculationService` (`renew`, policy, `ActiveLoan.renewals/renewalBlocker`), `ReturnPage`, `AppShell` (library name), `Main`, `AuditActionLabels`, and date display in Dashboard, History, Return, Students, Book details and Issue pages.
- Tests: `SettingsServiceTest`, `DisplayFormatsTest`, `RenewalServiceTest`.

## Tests
New tests: DisplayFormats 6, SettingsService 14, Renewals 12 = 32. Expected `mvn test` total: **243**.

## Manual checklist
1. Sign in as administrator, open **System Settings**. Change the library name, Save: the sidebar title changes immediately.
2. Enter an invalid value (e.g. default days 0, or longest 5 with default 14). Save: a list of problems appears and nothing is saved.
3. Tick **Allow students to renew a loan**, Save. Issue a book, open Return Book, select the loan: **Renew loan** is enabled. Renew: the due date moves by the default period and the toast shows "renewal 1 of 1".
4. Try renewing again: the button is disabled with the limit message. Raise the limit to 2 and it works again.
5. Turn renewals off: the button is disabled ("turned off in System Settings").
6. Change the date format to `dd/MM/yyyy`: Dashboard, History, Issue, Return, Students and Book details all show dates in that format.
7. Sign in as a librarian: **System Settings** is not in the sidebar.
8. (Audit viewer comes in 5.2.) Settings changes are already recorded in the database.
