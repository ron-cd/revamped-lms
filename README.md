# Library Management System

Offline desktop app (Java 21, JavaFX, SQLite) for a student library. Windows target.
**Current phase: 5 (administration and reporting), steps done: 5.1 system settings, 5.2 audit log viewer, 5.3 notifications, 5.4 backup and restore, 5.5 reports (PDF and CSV).** Phase 4 (core modules) is complete. See `docs/`.

## Requirements to build
- JDK 21
- Maven 3.9+ (internet needed once to download dependencies)

## Run
```
mvn javafx:run
```
Data is stored in `%LOCALAPPDATA%\LibraryManagementSystem\` (database, logs, backups, reports, covers).
Override for testing: `mvn javafx:run -Dlms.data.dir=C:\temp\lms-test`
(on first run you are asked to create the administrator; there is no default password).

## Test
```
mvn test
python scripts/test_schema.py      # schema rules checked directly against SQLite
```
