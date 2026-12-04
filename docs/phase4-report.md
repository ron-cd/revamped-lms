# Phase 4 — Core Modules: Report

## Implemented (all approved)
| Step | Module | Highlights |
|---|---|---|
| 4.1 | Authentication | BCrypt, lockout after repeated failures, inactivity timeout, forced password change, no default password (first-run admin setup) |
| 4.2 | User management | Create/edit/deactivate users, reset to a temporary password, three roles, last-administrator protection |
| 4.3 | Student management | Register/edit/deactivate, configurable student ID format, profile with loan counts |
| 4.4 | Book and copy management | Titles, copies, archive, copy status, details dialog |
| 4.5 | Issue Book | Multi-copy checkout, per-student eligibility (inactive, limit, overdue), due date rules |
| 4.6 | Return Book | Good / minor damage / damaged / lost, copy status follows condition, days late shown (no fines) |
| 4.7 | Transaction History | Filters, sort, paging, details, CSV export (formula-safe), administrator-only reversal with a reason |
| 4.8 | Dashboard | Six live statistics, overdue and due-soon panels, recent activity, quick actions (no date, no Notes) |

## Where the rules live
- **Services** hold every permission check, validation and business rule. Controllers only call services; there is no SQL in controllers and no logic in FXML.
- **Database** backs the critical invariants: one active loan per copy, append-only audit log and corrections, loans cannot be deleted, a copy cannot be marked available while loaned.
- **Audit log**: every sensitive action is recorded; passwords and secrets are never written.

## Tests
`mvn test` after Phase 4: **212 tests** (authentication, users, students, books, circulation, returns, transaction history/CSV, dashboard, migrations, student ID format).

## Known issues and decisions to remember
- Reversal is the only correction type; there is no "correct the return condition" action.
- "Registered Students" counts active and inactive students.
- Session timeout and similar values are fixed until System Settings (Phase 5.1).
- Notifications, Audit Log viewer, Backup/Restore and Reports are still "Coming soon" pages (Phase 5).
- The UI Gallery is a dev-only page and is removed in Phase 7.

## Remaining
Phase 5 (settings, audit viewer, notifications, backup/restore, reports), Phase 6 (QA, UI tests), Phase 7 (installer, cleanup).

## How to run
```
mvn test
mvn javafx:run
```
