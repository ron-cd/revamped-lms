# Phase 5.4 — Backup and Restore

Open **Backup and Restore** in the sidebar (Administration section). Only administrators (permission `BACKUP_MANAGE`) can see or use it; the check is in `BackupService`, not only in the menu.

## What a backup is
One ordinary database file holding **all** library records (books, students, loans, accounts, settings, audit log). It is written with SQLite's own snapshot (`VACUUM INTO`), so it is consistent even while the application is open and in use. It is written as `*.partial`, checked, and only then renamed to its final name, so a crash or a full disk never leaves something that looks like a good backup but is not.

File names look like `library-backup-20261202-111900-manual.db`. The time in the name is **UTC** (the screen shows it in your local time). The word at the end is the type:
- `manual` — made by "Back up now". **Never deleted by the application.**
- `auto` — made automatically. The newest N are kept (N = setting, 1–365, default 14); older ones are removed.
- `safety` — made automatically just before a restore. The newest 5 are kept.

The backup folder is the history: the table on the screen lists the files in it (Saved, Type, File, Size; 15 per page, newest first). Files that are not backups are ignored and never touched.

> The `backup_history` table from the first migration is deliberately **not used**. A restore replaces the whole database, so any rows written there afterwards would be lost, and the table could disagree with the files actually in the folder. The files themselves are the truth.

## Settings (System Settings → Backups)
| Setting | Meaning |
|---|---|
| Back up automatically | on/off (default off) |
| How often | once a day / once a week |
| Automatic backups to keep | 1–365 (default 14) |
| Backup folder | blank = `%LOCALAPPDATA%\LibraryManagementSystem\backups`. Pick any existing, writable folder with **Browse**. It cannot be the folder that holds the live database. |

**Recommendation:** use a folder on another drive or a USB disk. A backup on the same disk protects against mistakes, not against the disk failing.

## Automatic backups
Checked when the application starts and every 30 minutes while it stays open. A backup is made when the newest *automatic* backup is from an earlier calendar day (daily) or 7 or more days ago (weekly). If the computer was off for days, one backup is made at the next start. They only run while the application is open (it is an offline desktop app with no background service). A failed attempt is tried at most once per calendar day per run, so a missing USB disk produces one notification, not one every half hour.

## Restore
1. Select a backup in the list and choose **Restore selected...**, or choose **Restore from another file...** to pick a `.db` file (for example from a USB disk).
2. Confirm. The warning says everything will be replaced and everyone will be signed out.
3. The application then: copies the file to a temporary file next to the database → checks it → brings an older backup up to date (versioned migrations, on the copy only) → saves a **safety copy** of the current data → waits until nothing else is using the database → moves the checked file into place → records the restore in the audit log.
4. You are taken to the sign-in screen. Sign in with an account **from the restored data**.

A file is refused (and nothing changes) when it: is missing, empty or not a database; fails SQLite's integrity check; lacks the library tables; was made by a **newer** version of the application; has no active administrator account (nobody could sign in); or is the live database itself. If the safety copy cannot be saved (for example the folder is full or missing) the restore does not start.

To undo a restore, restore the `safety` file that was created for it.

**Check selected** runs the same checks on a backup without restoring it.

## Audit log and notifications
`BACKUP_COMPLETED`, `BACKUP_FAILED`, `RESTORE_COMPLETED`, `RESTORE_FAILED` are written to the audit log with readable details (never any password or secret). Notifications: backup completed/failed and restore failed follow the "Backup completed or failed" preference; "Database restored" follows the "Administrative events" preference. The restore entry is written into the restored data with no user id, because the person who ran it may not exist in the backup; the name is in the details.

## Safety design (why it is built this way)
- **One gate for the database file.** `DatabaseManager` now has a shared/exclusive lock: every normal operation holds the shared side, a restore takes the exclusive side, so the file is only replaced while nothing is reading or writing it.
- **WAL is flushed first.** Before the swap the write-ahead log is checkpointed; if that fails, the restore stops *before* any file is touched.
- **Nothing is edited in place.** The original database is replaced by a single move of a fully prepared file; if that fails, the original is still there.
- **No sign-out through the normal path after a restore**, because that would write to the restored data for a user that may not exist there.
- Everything is local and offline.

## If the application cannot start at all
The Restore screen is only reachable when the application starts. If the database file itself is damaged: close the application, rename `%LOCALAPPDATA%\LibraryManagementSystem\database\library.db` (and delete `library.db-wal` / `library.db-shm` if present), copy a backup file into that folder and name it `library.db`, then start the application.

## Files
- New: `database/repositories/BackupRepository` (all backup SQL), `services/BackupService`, `controllers/BackupPage`
- Changed: `DatabaseManager` (`exclusive`), `MigrationRunner` (`latestVersion`, `forDatabase`), `SettingsService` and `SettingsPage` (four backup settings, Browse), `NotificationService` (restore events), `AuditActionLabels`, `Main` (service, page, 30-minute check, post-restore sign-in), version 0.5.4.
- Tests: `BackupServiceTest` (33), one new in `NotificationServiceTest`.

## Tests
Expected `mvn test` total: **320** (286 + 34). They cover: permissions on every operation; file naming, same-second collisions, partial-file cleanup, ignoring foreign files; the backup holding the data from when it was made; paging; custom, missing and live-database folders; settings validation and saving; retention (automatic only; manual never deleted; safety limited to 5); daily/weekly due logic, one attempt per day, failure recorded once; verifying good, empty, text, wrong-schema, newer-version, no-administrator and damaged files; restore replacing data with a safety copy, undoing a restore, restoring from outside the folder, refusing bad files without changing anything, refusing the live database, upgrading an older backup, failing cleanly without a safety copy; and the exclusive gate.

## Manual checklist (on your PC)
1. Sign in as administrator → **Backup and Restore** → **Back up now**. A row appears and a toast confirms.
2. Add a test student, make another backup, then add a second test student.
3. Select the first backup → **Check selected** → "Backup is good".
4. **Restore selected...** → confirm. The sign-in screen appears. Sign in: only the first student exists; a `Before restore` row exists in the list.
5. Restore the `Before restore` row: both students are back.
6. System Settings → Backups: turn on automatic backups, set a folder on a USB disk, save; restart the app: an `Automatic` row appears in that folder.
7. Pick a random text file renamed `x.db` with **Restore from another file...**: a clear refusal, data unchanged.
8. Sign in as a librarian: **Backup and Restore** is not in the menu.
9. Notifications (bell): "Backup completed" and "Database restored" appear for the administrator only.

## Honest limits
- The SQLite calls (`VACUUM INTO`, integrity check, checkpoint, file swap) were replayed against real SQLite in Python and the Java compiled against stubs, but the Java/JDBC path could not be run in this environment; `mvn test` on your PC is the real check.
- Restoring a very large file copies it three times (verify copy, safety copy, replacement); fine for a school library, slow for gigabytes.
