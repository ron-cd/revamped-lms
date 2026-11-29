# Phase 4.8 — Dashboard

The first screen after sign-in. It reloads every time you open it, and **Refresh** (top bar) reloads it on demand.
Every number and row is counted from the database; nothing is hardcoded. As required, there is **no date display and no Notes section**.

## Statistics (six cards)
| Card | Counts |
|---|---|
| Total Books | book titles that are not archived |
| Available Copies | copies with status Available, of books that are not archived |
| Registered Students | all students (active and inactive) |
| Currently Issued | loans still out |
| Overdue Books | open loans past their due date (due today is not overdue). No fines, only a count |
| Damaged Copies | copies marked Damaged |

## Panels
- **Overdue books**: how many books and students, how long the longest is overdue, and the five longest overdue loans.
- **Upcoming due dates**: loans due today through the next 7 days, soonest first (count plus the first five).
- **Recent borrowing transactions** and **Recent return transactions**: the latest five of each (lost books show as Lost; reversed loans are left out).
- **Recent system activity**: the latest eight audit entries in plain language. Successful sign-ins are left out to cut noise (the full log comes with the Audit Logs screen in Phase 5).
- Panels with a **View all** button open the screen that has the full list (Return Book, Transaction History).

## Quick actions
Issue Book, Return Book, Add Book, Add Student. Add Book and Add Student open the add dialog straight away. Each button only shows if the user has the permission.
**Generate Report** is not there yet because Reports are built in Phase 5; the button will be added then, so there is no dead button.

## What each role sees (decided in `DashboardService`)
| Section | Rule |
|---|---|
| Statistics | everyone who can open the dashboard (all three roles) |
| Recent borrowing / returns | Administrator, Librarian: everyone's. Assistant: only what they issued or took back (titles say "Your ...") |
| Overdue and due soon | anyone who can process returns (all three roles) |
| Recent activity | Administrator: everything. Librarian and Assistant: only their own actions ("Your recent activity") |
A section the user may not see is not built at all, not just hidden.

## Files
- `services/DashboardService`, `database/repositories/DashboardRepository`, `services/AuditActionLabels` (plain-language action names, reused by the audit screen later)
- `controllers/DashboardPage`; wired in `Main` (`Page.DASHBOARD`); `.dash-row` style in `theme.css`
- `navigation/PageIntent` and `AppShell.navigate(page, intent)` / `takeIntent()`: lets a shortcut open another screen's add dialog. `BooksPage` and `StudentsPage` honour it.
- Tests: `DashboardServiceTest` (14)

## Verification status
Run by you on Windows: *pending*. In the build workspace the service and repository compile against the JDK, and every dashboard query was replayed
against the schema with edge cases (archived books, reversed loans, due today, the 7-day boundary, lost and damaged returns, role scoping): all passed.
The screen and the JUnit tests have not been run here.

## Manual check list
1. Fresh data: every card shows 0 and each panel says there is nothing to show. No date and no Notes anywhere.
2. Add a book with 2 copies and a student, issue one copy: Available Copies drops by 1, Currently Issued rises by 1, the borrowing panel lists it.
3. Return it as Damaged: Damaged Copies becomes 1 and the return shows in the returns panel with a red Damaged badge.
4. Make a loan overdue (issue with a due date, then change your PC date, or use Transaction History data from earlier): Overdue Books and the overdue panel update, with days overdue and no money amounts.
5. Click the quick actions: Issue Book and Return Book open those screens; Add Book and Add Student open their add dialogs.
6. Sign in as Assistant and Librarian: the Assistant's lists say "Your ..." and activity is only their own; neither sees other people's activity.
7. Do something on another screen, come back to the Dashboard (or press Refresh): numbers are current.
