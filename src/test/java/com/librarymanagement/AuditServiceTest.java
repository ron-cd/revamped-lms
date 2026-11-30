package com.librarymanagement;

import com.librarymanagement.database.DatabaseManager;
import com.librarymanagement.database.MigrationRunner;
import com.librarymanagement.database.repositories.AuditRepository;
import com.librarymanagement.database.repositories.SettingsRepository;
import com.librarymanagement.database.repositories.UserRepository;
import com.librarymanagement.security.AuthorizationException;
import com.librarymanagement.security.PasswordHasher;
import com.librarymanagement.security.Session;
import com.librarymanagement.services.AuditActionLabels;
import com.librarymanagement.services.AuditService;
import com.librarymanagement.services.AuditService.AuditCategory;
import com.librarymanagement.services.AuditService.AuditEntry;
import com.librarymanagement.services.AuditService.AuditFilter;
import com.librarymanagement.services.AuditService.AuditSort;
import com.librarymanagement.services.AuthService;
import com.librarymanagement.services.PageResult;
import com.librarymanagement.services.SetupService;
import com.librarymanagement.validation.BusinessRuleException;
import com.librarymanagement.validation.ValidationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class AuditServiceTest {

    static final class FixedClock extends Clock {
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return Instant.parse("2026-11-23T12:00:00Z"); }
    }

    static final String PW = "Str0ngPassw0rd";
    static final String TAG = "zz"; // marks the rows these tests add, so they are easy to isolate

    @TempDir Path tmp;
    DatabaseManager db;
    AuditRepository audit;
    AuditService svc;
    Session admin;
    Session librarian;
    Session assistant;

    @BeforeEach
    void setUp() {
        db = new DatabaseManager(tmp.resolve("t.db"));
        new MigrationRunner(db).migrate();
        Clock clock = new FixedClock();
        PasswordHasher hasher = new PasswordHasher();
        UserRepository users = new UserRepository();
        audit = new AuditRepository();
        new SetupService(db, users, audit, hasher).createInitialAdministrator("admin", "Admin", PW.toCharArray(), PW.toCharArray());
        db.inTransaction(c -> {
            users.insert(c, "lib", hasher.hash(PW.toCharArray()), "Lia Librarian", 2);
            users.insert(c, "asst", hasher.hash(PW.toCharArray()), "Asst One", 3);
            return null;
        });
        AuthService auth = new AuthService(db, users, new SettingsRepository(), audit, hasher, clock);
        admin = auth.login("admin", PW.toCharArray());
        librarian = auth.login("lib", PW.toCharArray());
        assistant = auth.login("asst", PW.toCharArray());
        svc = new AuditService(db, audit, ZoneOffset.UTC);
    }

    // ---- helpers
    /** Adds an entry now (user 1 = admin, 2 = librarian, 3 = assistant, null = nobody). */
    void put(Long userId, String action, String type, String id, String details) {
        db.inTransaction(c -> {
            audit.append(c, userId, action, type, id, details);
            return null;
        });
    }

    /** Adds an entry with an exact stored time. */
    void putAt(String createdAtUtc, String details) {
        db.inTransaction(c -> {
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO audit_logs(user_id, action, details, created_at) VALUES(1, 'SETTING_CHANGED', ?, ?)")) {
                ps.setString(1, details);
                ps.setString(2, createdAtUtc);
                ps.executeUpdate();
            }
            return null;
        });
    }

    AuditFilter search(String text) {
        return new AuditFilter(text, null, null, null, null, AuditSort.NEWEST);
    }

    List<AuditEntry> list(AuditFilter f) {
        return svc.list(admin, f, 0, 200).items();
    }

    List<String> detailsOf(AuditFilter f) {
        return list(f).stream().map(AuditEntry::details).toList();
    }

    int count(String sql, Object... args) {
        return db.inTransactionless(c -> {
            try (PreparedStatement ps = c.prepareStatement(sql)) {
                for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
                try (ResultSet rs = ps.executeQuery()) { rs.next(); return rs.getInt(1); }
            }
        });
    }

    // ---- permissions
    @Test
    void onlyAdministratorsCanViewOrExport() {
        for (Session s : List.of(librarian, assistant)) {
            assertThrows(AuthorizationException.class, () -> svc.list(s, AuditFilter.none(), 0, 20));
            assertThrows(AuthorizationException.class, () -> svc.exportCsv(s, AuditFilter.none(), tmp.resolve("x.csv")));
        }
        assertFalse(Files.exists(tmp.resolve("x.csv")));
        assertTrue(svc.list(admin, AuditFilter.none(), 0, 20).total() > 0);
    }

    @Test
    void realActivityShowsUp() {
        List<String> codes = list(AuditFilter.none()).stream().map(AuditEntry::actionCode).toList();
        assertTrue(codes.contains("INITIAL_ADMIN_CREATED"), codes.toString());
        assertTrue(codes.contains("LOGIN_SUCCESS"), codes.toString());
    }

    // ---- reading
    @Test
    void entriesCanBeSortedNewestOrOldestFirst() {
        put(1L, "SETTING_CHANGED", null, null, "zz-A");
        put(1L, "SETTING_CHANGED", null, null, "zz-B");
        put(1L, "SETTING_CHANGED", null, null, "zz-C");
        assertEquals(List.of("zz-C", "zz-B", "zz-A"), detailsOf(search(TAG)));
        assertEquals(List.of("zz-A", "zz-B", "zz-C"),
                detailsOf(new AuditFilter(TAG, null, null, null, null, AuditSort.OLDEST)));
    }

    @Test
    void entriesAreMadeReadable() {
        db.inTransaction(c -> {
            audit.append(c, 1L, "LOAN_RENEWED", "transaction_item", "5", "zz-details", "2026-11-23", "2026-12-07");
            return null;
        });
        AuditEntry e = list(search(TAG)).get(0);
        assertEquals("Admin", e.userName());
        assertEquals("admin", e.username());
        assertEquals("LOAN_RENEWED", e.actionCode());
        assertEquals("Renewed a loan", e.action());
        assertEquals("Borrowing and returns", e.category());
        assertEquals("Transaction item", e.entityType());
        assertEquals("5", e.entityId());
        assertEquals("2026-11-23", e.oldValue());
        assertEquals("2026-12-07", e.newValue());
        assertTrue(e.timeUtc().endsWith("Z"));
    }

    @Test
    void entriesWithoutAUserSayNotSignedIn() {
        put(null, "LOGIN_FAILED", "user", null, "zz-unknown name");
        AuditEntry e = list(search(TAG)).get(0);
        assertEquals("Not signed in", e.userName());
        assertNull(e.username());
        assertEquals("Sign-in and accounts", e.category());
    }

    // ---- searching and filtering
    @Test
    void searchLooksAtDetailsRecordAndUser() {
        put(1L, "STUDENT_CREATED", "student", "zz-777", "student_no=S1");
        put(2L, "BOOK_CREATED", "book", "9", "title=zz-needle");
        put(2L, "BOOK_UPDATED", "book", "10", "nothing special");
        assertEquals(1, list(search("zz-777")).size(), "record id");
        assertEquals(1, list(search("zz-needle")).size(), "details");
        assertEquals(2, list(search("Lia Lib")).stream().filter(e -> e.actionCode().startsWith("BOOK_")).count(), "user name");
        assertEquals(1, list(search("book_updated")).size(), "action code");
    }

    @Test
    void searchMatchesTheReadableActionName() {
        put(1L, "LOAN_RENEWED", "transaction_item", "1", "zz-label");
        List<AuditEntry> found = list(search("Renewed a l"));
        assertEquals(1, found.size());
        assertEquals("zz-label", found.get(0).details());
    }

    @Test
    void searchWildcardsAreTakenLiterally() {
        put(1L, "SETTING_CHANGED", null, null, "zz-100%");
        put(1L, "SETTING_CHANGED", null, null, "zz-1000");
        put(1L, "SETTING_CHANGED", null, null, "zz_a");
        put(1L, "SETTING_CHANGED", null, null, "zzXa");
        assertEquals(List.of("zz-100%"), detailsOf(search("100%")));
        assertEquals(List.of("zz_a"), detailsOf(search("zz_a")));
    }

    @Test
    void userFilterMatchesNameOrUsername() {
        put(2L, "BOOK_CREATED", "book", "1", "zz-by-lia");
        put(3L, "BOOK_CREATED", "book", "2", "zz-by-asst");
        assertEquals(List.of("zz-by-lia"), detailsOf(new AuditFilter(TAG, "Lia", null, null, null, AuditSort.NEWEST)));
        assertEquals(List.of("zz-by-asst"), detailsOf(new AuditFilter(TAG, "asst", null, null, null, AuditSort.NEWEST)));
    }

    @Test
    void categoryFilterMatchesWholePrefixesOnly() {
        put(null, "LOGIN_FAILED", "user", null, "zz-signin");
        put(null, "LOGINX_TEST", null, null, "zz-lookalike"); // "_" must not act as a wildcard
        put(1L, "STUDENT_CREATED", "student", "1", "zz-student");
        put(1L, "TRANSACTION_REVERSED", "transaction_item", "1", "zz-reversed");
        put(1L, "TRANSACTIONS_EXPORTED", "transaction", null, "zz-export");
        put(1L, "SETTING_CHANGED", null, "x", "zz-setting");

        assertEquals(List.of("zz-signin"), detailsOf(filter(AuditCategory.SIGN_IN)));
        assertEquals(List.of("zz-student"), detailsOf(filter(AuditCategory.STUDENTS)));
        assertEquals(List.of("zz-export", "zz-reversed"), detailsOf(filter(AuditCategory.CIRCULATION)));
        assertEquals(List.of("zz-setting"), detailsOf(filter(AuditCategory.SETTINGS)));
        assertEquals(AuditCategory.OTHER, AuditCategory.of("LOGINX_TEST"));
    }

    private AuditFilter filter(AuditCategory c) {
        return new AuditFilter(TAG, null, c, null, null, AuditSort.NEWEST);
    }

    @Test
    void dateFilterUsesTheComputersTimeZoneAndIncludesBothEndDays() {
        // Manila is UTC+8: 21 November there runs from 2026-11-20T16:00Z up to (not including) 2026-11-21T16:00Z.
        AuditService manila = new AuditService(db, audit, ZoneId.of("Asia/Manila"));
        putAt("2026-11-20T15:59:59Z", "zz-before");
        putAt("2026-11-20T16:00:00Z", "zz-start");
        putAt("2026-11-21T15:59:59Z", "zz-end");
        putAt("2026-11-21T16:00:00Z", "zz-after");
        LocalDate day = LocalDate.of(2026, 11, 21);
        AuditFilter f = new AuditFilter(TAG, null, null, day, day, AuditSort.OLDEST);
        assertEquals(List.of("zz-start", "zz-end"),
                manila.list(admin, f, 0, 50).items().stream().map(AuditEntry::details).toList());
        // The same days in UTC pick different rows.
        assertEquals(List.of("zz-end", "zz-after"), detailsOf(f));
        // Open-ended ranges.
        assertEquals(List.of("zz-after"), manila.list(admin,
                new AuditFilter(TAG, null, null, day.plusDays(1), null, AuditSort.NEWEST), 0, 50).items().stream()
                .map(AuditEntry::details).toList());
        assertEquals(List.of("zz-before"), manila.list(admin,
                new AuditFilter(TAG, null, null, null, day.minusDays(1), AuditSort.NEWEST), 0, 50).items().stream()
                .map(AuditEntry::details).toList());
    }

    @Test
    void aFromDateAfterTheToDateIsRefused() {
        AuditFilter f = new AuditFilter(null, null, null, LocalDate.of(2026, 11, 22), LocalDate.of(2026, 11, 21), AuditSort.NEWEST);
        assertThrows(ValidationException.class, () -> svc.list(admin, f, 0, 20));
    }

    @Test
    void pagingReturnsTheTotalAndTheRightSlice() {
        for (int i = 1; i <= 7; i++) put(1L, "SETTING_CHANGED", null, null, "zz-" + i);
        PageResult<AuditEntry> first = svc.list(admin, search(TAG), 0, 3);
        PageResult<AuditEntry> last = svc.list(admin, search(TAG), 6, 3);
        assertEquals(7, first.total());
        assertEquals(List.of("zz-7", "zz-6", "zz-5"), first.items().stream().map(AuditEntry::details).toList());
        assertEquals(List.of("zz-1"), last.items().stream().map(AuditEntry::details).toList());
    }

    // ---- export
    @Test
    void exportWritesAnExcelSafeCsv() throws IOException {
        put(1L, "SETTING_CHANGED", "setting", "a", "zz-=1+1");
        put(1L, "SETTING_CHANGED", "setting", "b", "zz-plain, with comma");
        put(1L, "SETTING_CHANGED", "setting", "c", "=SUM(A1)"); // not matched by the filter below
        Path file = tmp.resolve("audit.csv");

        int written = svc.exportCsv(admin, search(TAG), file);

        assertEquals(2, written);
        String text = Files.readString(file, StandardCharsets.UTF_8);
        assertTrue(text.startsWith("﻿"), "byte order mark for Excel");
        String[] lines = text.substring(1).split("\r\n");
        assertEquals(3, lines.length, text);
        assertTrue(lines[0].startsWith("ID,Time (UTC),User,Username,Action,Action code,Category"));
        assertTrue(text.contains("\"zz-plain, with comma\""));
        assertFalse(text.contains("=SUM(A1)"));
    }

    @Test
    void exportNeutralisesCellsThatStartLikeFormulas() throws IOException {
        put(1L, "SETTING_CHANGED", "setting", "a", "=1+1");
        Path file = tmp.resolve("f.csv");
        svc.exportCsv(admin, new AuditFilter("=1+1", null, null, null, null, AuditSort.NEWEST), file);
        String text = Files.readString(file, StandardCharsets.UTF_8);
        assertTrue(text.contains("'=1+1"), text);
        assertFalse(text.contains(",=1+1"));
    }

    @Test
    void exportsAreRecordedInTheAuditLog() throws IOException {
        put(1L, "SETTING_CHANGED", null, null, "zz-one");
        put(1L, "SETTING_CHANGED", null, null, "zz-two");
        svc.exportCsv(admin, search(TAG), tmp.resolve("a.csv"));

        assertEquals(1, count("SELECT COUNT(*) FROM audit_logs WHERE action = 'AUDIT_EXPORTED' AND user_id = 1 AND entity_type = 'audit_log'"));
        List<AuditEntry> exported = list(new AuditFilter("Exported the audit", null, null, null, null, AuditSort.NEWEST));
        assertEquals(1, exported.size());
        assertTrue(exported.get(0).details().contains("records=2"), exported.get(0).details());
        assertTrue(exported.get(0).details().contains("search=zz"), exported.get(0).details());
        assertEquals("Backup, reports and system", exported.get(0).category());
        // The file holds the two matching entries only, not its own export record.
        assertEquals(3, Files.readAllLines(tmp.resolve("a.csv"), StandardCharsets.UTF_8).size());
    }

    @Test
    void exportWithNothingToExportIsRefused() {
        Path file = tmp.resolve("none.csv");
        BusinessRuleException e = assertThrows(BusinessRuleException.class, () -> svc.exportCsv(admin, search("no-such-text"), file));
        assertTrue(e.getMessage().contains("no audit entries"));
        assertFalse(Files.exists(file));
        assertEquals(0, count("SELECT COUNT(*) FROM audit_logs WHERE action = 'AUDIT_EXPORTED'"));
    }

    @Test
    void anUnwritableExportLocationGivesAFriendlyError() {
        put(1L, "SETTING_CHANGED", null, null, "zz-one");
        Path bad = tmp.resolve("missing-folder").resolve("a.csv");
        BusinessRuleException e = assertThrows(BusinessRuleException.class, () -> svc.exportCsv(admin, search(TAG), bad));
        assertTrue(e.getMessage().contains("could not be written"));
        assertEquals(0, count("SELECT COUNT(*) FROM audit_logs WHERE action = 'AUDIT_EXPORTED'"));
    }

    // ---- protection and labels
    @Test
    void theDatabaseRefusesToChangeOrDeleteEntries() {
        put(1L, "SETTING_CHANGED", null, null, "zz-keep");
        assertThrows(Exception.class, () -> db.inTransaction(c -> {
            try (Statement st = c.createStatement()) { st.executeUpdate("UPDATE audit_logs SET details = 'edited'"); }
            return null;
        }));
        assertThrows(Exception.class, () -> db.inTransaction(c -> {
            try (Statement st = c.createStatement()) { st.executeUpdate("DELETE FROM audit_logs"); }
            return null;
        }));
        assertEquals(1, count("SELECT COUNT(*) FROM audit_logs WHERE details = 'zz-keep'"));
    }

    @Test
    void categoriesAndLabelSearchWork() {
        assertEquals(AuditCategory.SIGN_IN, AuditCategory.of("LOGIN_FAILED"));
        assertEquals(AuditCategory.SIGN_IN, AuditCategory.of("PASSWORD_CHANGED"));
        assertEquals(AuditCategory.USERS, AuditCategory.of("ROLE_CHANGED"));
        assertEquals(AuditCategory.BOOKS, AuditCategory.of("COPY_ADDED"));
        assertEquals(AuditCategory.CIRCULATION, AuditCategory.of("TRANSACTIONS_EXPORTED"));
        assertEquals(AuditCategory.SYSTEM, AuditCategory.of("AUDIT_EXPORTED"));
        assertEquals(AuditCategory.OTHER, AuditCategory.of("SOMETHING_NEW"));
        assertEquals(AuditCategory.OTHER, AuditCategory.of(null));
        assertTrue(AuditActionLabels.codesMatching("renew").contains("LOAN_RENEWED"));
        assertTrue(AuditActionLabels.codesMatching("  ").isEmpty());
        assertTrue(AuditActionLabels.codesMatching(null).isEmpty());
    }
}
