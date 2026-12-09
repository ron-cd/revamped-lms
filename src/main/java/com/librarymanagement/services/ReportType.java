package com.librarymanagement.services;

import java.util.Arrays;
import java.util.List;

/**
 * Every report the application can produce, grouped the way the Reports screen offers them. The overdue-students
 * report belongs to the Students group and is also offered under Overdue.
 */
public enum ReportType {
    INVENTORY_COMPLETE(Group.INVENTORY, "Complete book inventory",
            "Every title with how many copies it has and what state they are in.", false, false),
    INVENTORY_AVAILABLE(Group.INVENTORY, "Available books",
            "Every copy on the shelf that can be borrowed today.", false, false),
    INVENTORY_BORROWED(Group.INVENTORY, "Borrowed books",
            "Every copy that is out on loan, who has it and when it is due.", false, false),
    INVENTORY_DAMAGED(Group.INVENTORY, "Damaged books",
            "Every copy currently marked damaged.", false, false),
    INVENTORY_LOST(Group.INVENTORY, "Lost books",
            "Every copy currently marked lost.", false, false),
    INVENTORY_BY_CATEGORY(Group.INVENTORY, "Inventory by category",
            "Titles and copies in each category.", false, false),

    CIRCULATION_DAILY(Group.CIRCULATION, "Daily circulation",
            "Books issued, returned and lost on each day of the period.", true, false),
    CIRCULATION_MONTHLY(Group.CIRCULATION, "Monthly circulation",
            "Books issued, returned and lost in each month of the period.", true, false),
    CIRCULATION_RETURNS(Group.CIRCULATION, "Returned books",
            "Every return in the period with how late it was and its condition.", true, false),
    CIRCULATION_MOST_BORROWED(Group.CIRCULATION, "Most borrowed books",
            "The titles borrowed most often in the period.", true, false),
    CIRCULATION_LEAST_BORROWED(Group.CIRCULATION, "Least borrowed books",
            "The titles borrowed least in the period, including titles nobody borrowed.", true, false),

    STUDENTS_REGISTERED(Group.STUDENTS, "Registered students",
            "Every registered student with grade, section and status.", false, false),
    STUDENTS_HISTORY(Group.STUDENTS, "Student borrowing history",
            "Every book one student borrowed in the period.", true, true),
    STUDENTS_MOST_ACTIVE(Group.STUDENTS, "Most active borrowers",
            "The students who borrowed the most books in the period.", true, false),
    STUDENTS_OVERDUE(Group.STUDENTS, "Students with overdue books",
            "Students who have at least one book past its due date, right now.", false, false, Group.OVERDUE),

    OVERDUE_CURRENT(Group.OVERDUE, "Overdue books",
            "Every book past its due date and not yet returned, with how many days overdue.", false, false),
    OVERDUE_DURATION(Group.OVERDUE, "Overdue duration summary",
            "How many overdue books fall in each length of time overdue.", false, false);

    public enum Group {
        INVENTORY("Inventory"), CIRCULATION("Circulation"), STUDENTS("Students"), OVERDUE("Overdue");

        private final String title;

        Group(String title) { this.title = title; }

        public String title() { return title; }
    }

    private final Group group;
    private final String title;
    private final String description;
    private final boolean usesRange;
    private final boolean usesStudent;
    private final List<Group> alsoIn;

    ReportType(Group group, String title, String description, boolean usesRange, boolean usesStudent, Group... alsoIn) {
        this.group = group;
        this.title = title;
        this.description = description;
        this.usesRange = usesRange;
        this.usesStudent = usesStudent;
        this.alsoIn = List.of(alsoIn);
    }

    public Group group()          { return group; }
    public String title()         { return title; }
    public String description()   { return description; }
    /** True when the report needs a first and last day. */
    public boolean usesRange()    { return usesRange; }
    /** True when the report is about one chosen student. */
    public boolean usesStudent()  { return usesStudent; }

    public boolean isIn(Group g) {
        return group == g || alsoIn.contains(g);
    }

    /** The reports offered under a group, in display order. */
    public static List<ReportType> in(Group g) {
        return Arrays.stream(values()).filter(t -> t.isIn(g)).toList();
    }

    @Override
    public String toString() {
        return title;
    }
}
