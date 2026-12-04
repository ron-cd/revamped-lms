# Phase 5.3 — Notifications

Everything is local: no internet, no push service. Open **Notifications** in the sidebar (Insights section) or click the **bell** in the top bar. The bell shows how many notifications are new (unread and not archived).

## Where notifications come from
**Scheduled local checks** (run after every page change and every 5 minutes while the app is open):
| Notification | When | Notes |
|---|---|---|
| **Overdue books** | at least one open loan is past its due date | one summary, e.g. "3 books are overdue, borrowed by 2 students" |
| **Books due soon** | open loans due today or within the next N days (N is set in System Settings, default 3) | one summary |

Each of these is **one notification that is updated in place**. It becomes unread again only when the set of loans it describes changes (a new loan goes overdue, one is returned, you change N). A summary you have read stays read, and one you archived stays archived, until the situation changes. When nothing is overdue / due soon any more, its summary is archived automatically. This keeps the list from filling up with the same message every day.

**Real application events** (read from the audit log):
| Notification | Event | Default |
|---|---|---|
| Books issued | books were issued to a student | off |
| Book returned | a book was returned | off |
| Account locked | too many failed sign-ins | on |
| Role changed | an administrator changed a user's role | on |
| Loan reversed | an administrator reversed a loan | on |
| Backup completed / failed | created by the backup module (step 5.4) | on |
| System warning | a system or database warning | always on |

Only events recorded after notifications were first checked, and no older than three days, are turned into notifications, so installing or updating never floods the list with history. Each event produces at most one notification, even across restarts.

## Who sees what
Everyone who may view notifications (administrator, librarian, assistant) sees the due-date summaries and the borrowing/return notices. Administrative events and system warnings need the matching administrator permissions; backup notices need the backup permission. This is enforced in `NotificationService`, which also refuses to change a notification the user may not see. Notifications are shared: when one person marks something as read, it is read for everyone who can see it.

## The screen
- **Show**: Unread (default), All (everything not archived), Archived; plus a type group filter (only groups you may see are listed).
- Columns: New badge, Time, Type, Title, Message; 25 per page.
- **Mark as read / Mark as unread**, **Archive / Restore** (archiving also marks it read), **Open** (jumps to Return Book, Transaction History or Audit Logs if you may use that screen).
- Double-click a row to read the whole message; opening a notification marks it read.
- Top bar: **Mark all as read** and **Clear read** (archives every notification that has been read; confirmation first).

## Settings
System Settings has a new **Notifications** section: due soon on/off and how many days ahead (1–14), overdue on/off, borrowing and return notices, backup notices, administrative events. Changes apply at the next check and are written to the audit log like any other setting.

## Database change
`V002__notification_state.sql` adds `notifications.state_key` (what a summary last described) and an index. It is a new versioned migration; existing data is untouched, and the first migration file is not modified.

## Files
- New: `services/NotificationService`, `database/repositories/NotificationRepository`, `controllers/NotificationsPage`, `db/migration/V002__notification_state.sql`
- Changed: `AuditRepository` (`maxId`, `eventsBetween`), `SettingsService` and `SettingsPage` (notification preferences), `AppShell` (navigation hook), `Main` (service, bell updates, 5-minute timer), `MigrationRunnerTest`, version 0.5.3.
- Tests: `NotificationServiceTest` (18), four new tests in `SettingsServiceTest`, one new in `MigrationRunnerTest`.

## Tests
Expected `mvn test` total: **286** (263 after 5.2, plus 23). They cover: permission checks on every operation; the overdue summary appearing once, staying quiet when unchanged or read, and returning when the set changes; automatic archiving when nothing is overdue; the configurable due-soon window; due today counting as due soon; switching a type off; event notifications (issued, returned, account locked, role changed, reversed loan, backups, system warnings); old history and events older than three days being ignored; one notification per event across a restart; message shortening; read/unread/archive/restore/clear; filters, paging and newest-first order; administrators-only visibility; refusing to touch notifications you may not see; and the notification preferences (defaults, saving, audit entries, range 1–14).

## Manual checklist
1. Issue a book with a due date a few days away, then open **Notifications** (or look at the bell): "Books due soon" appears.
2. To see an overdue summary you need an overdue loan; if none exists, skip, or ask me for a small test-data script.
3. In **System Settings → Notifications** tick "Each time books are issued or returned", save, issue and return a book: matching notices appear (they may take up to a page change to show).
4. Mark one as read, then archive it; switch **Show** to Archived and restore it.
5. **Mark all as read**: the bell count goes to zero. **Clear read** moves read ones to Archived.
6. Lock a test account by entering the wrong password repeatedly, then sign in as administrator: "Account locked" appears.
7. Sign in as a librarian: no administrative or backup notifications are visible.
