package com.asiet.aids.timetable.service;

import com.asiet.aids.timetable.dao.*;
import com.asiet.aids.timetable.model.*;
import com.asiet.aids.timetable.util.PasswordUtil;

import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;

import java.io.File;
import java.io.IOException;
import java.sql.SQLException;
import java.util.*;

/**
 * Imports classes from the clean template workbook (sheets: Classes, Teachers, Assignments).
 *
 * Two phases:
 *   analyze(file)  - reads and validates everything, writes NOTHING, returns a Report.
 *   execute(report) - writes the classes that passed validation.
 *
 * Each class is validated on its own. A class with ANY problem is skipped whole, so the
 * database never gets a half-built class. Classes that already exist in the database
 * (matched by class name) are left untouched.
 *
 * Insert order matches AddClassDialog:
 *   ClassGroup -> Batch (if split) -> Subject (if new) -> Teacher (if new)
 *   -> TeacherSubjectClass (one per class+subject) -> BatchAssignment (labs of split classes)
 */
public class ExcelImportService {

    private final RoomDAO roomDAO = new RoomDAO();
    private final SubjectDAO subjectDAO = new SubjectDAO();
    private final TeacherDAO teacherDAO = new TeacherDAO();
    private final ClassGroupDAO classGroupDAO = new ClassGroupDAO();
    private final BatchDAO batchDAO = new BatchDAO();
    private final BatchAssignmentDAO batchAssignmentDAO = new BatchAssignmentDAO();
    private final TeacherSubjectClassDAO tscDAO = new TeacherSubjectClassDAO();

    // ------------------------------------------------------------------
    // Result types
    // ------------------------------------------------------------------

    public static class Report {
        final List<PlannedClass> plan = new ArrayList<>();
        final List<String> skipped = new ArrayList<>();
        final List<String> warnings = new ArrayList<>();

        public boolean hasWork() {
            return !plan.isEmpty();
        }

        public String importedNames() {
            List<String> names = new ArrayList<>();
            for (PlannedClass pc : plan) names.add(pc.name);
            return String.join(", ", names);
        }

        public String summary() {
            StringBuilder sb = new StringBuilder();
            sb.append("WILL IMPORT (").append(plan.size()).append("): ")
              .append(plan.isEmpty() ? "none" : importedNames()).append("\n\n");
            if (!skipped.isEmpty()) {
                sb.append("SKIPPED (").append(skipped.size()).append("):\n");
                for (String s : skipped) sb.append("  - ").append(s).append("\n");
                sb.append("\n");
            }
            if (!warnings.isEmpty()) {
                sb.append("WARNINGS (").append(warnings.size()).append("):\n");
                for (String w : warnings) sb.append("  - ").append(w).append("\n");
            }
            return sb.toString();
        }
    }

    static class TeacherSpec {
        String name = "";
        String email = "";
        int maxHours = 20;
    }

    static class LabAssign {
        String batch;
        TeacherSpec teacher;
    }

    static class PlannedSubject {
        String code;
        String name;
        Subject.Type type;
        int weekly;
        int session;
        Subject existing;          // non-null if the subject code is already in the database
        String firstClass;         // class that first introduced a new subject in this import
        TeacherSpec tscTeacher;    // teacher stored in teacher_subject_class
        final List<LabAssign> labAssigns = new ArrayList<>();
    }

    static class PlannedClass {
        String name;
        int students;
        Room room;
        boolean split;
        final List<PlannedSubject> subjects = new ArrayList<>();
    }

    private static class ClassSpec {
        String name = "";
        String students = "";
        String room = "";
        String split = "";
    }

    // ------------------------------------------------------------------
    // Phase 1: analyze (no database writes)
    // ------------------------------------------------------------------

    public Report analyze(File xlsx) throws IOException, SQLException {
        Report report = new Report();

        List<Map<String, String>> classRows;
        List<Map<String, String>> teacherRows;
        List<Map<String, String>> assignRows;
        try (Workbook wb = WorkbookFactory.create(xlsx)) {
            classRows = readRows(requireSheet(wb, "Classes"));
            teacherRows = readRows(requireSheet(wb, "Teachers"));
            assignRows = readRows(requireSheet(wb, "Assignments"));
        }

        // reference data from the database
        List<Room> rooms = roomDAO.findAll();
        List<Room> labs = roomDAO.findByType(Room.Type.LAB);
        Map<String, Subject> dbSubjects = new HashMap<>();
        for (Subject s : subjectDAO.findAll()) dbSubjects.put(s.getSubjectCode().toLowerCase(), s);
        Set<String> dbClassNames = new HashSet<>();
        for (ClassGroup c : classGroupDAO.findAll()) dbClassNames.add(c.getClassName().toLowerCase());

        // teachers from the template, by name
        Map<String, TeacherSpec> teachersByName = new HashMap<>();
        for (Map<String, String> r : teacherRows) {
            TeacherSpec ts = new TeacherSpec();
            ts.name = val(r, "name");
            ts.email = val(r, "email");
            int mh = parsePositive(val(r, "max_weekly_hours"));
            if (mh > 0) ts.maxHours = mh;
            if (!ts.name.isEmpty()) teachersByName.put(ts.name.toLowerCase(), ts);
        }

        // included assignment rows, grouped by class
        Map<String, List<Map<String, String>>> byClass = new HashMap<>();
        for (Map<String, String> r : assignRows) {
            if (!"Y".equalsIgnoreCase(val(r, "include"))) continue;
            byClass.computeIfAbsent(val(r, "class_name").toLowerCase(), k -> new ArrayList<>()).add(r);
        }

        Map<String, PlannedSubject> importSubjects = new HashMap<>(); // new subjects introduced by accepted classes

        for (Map<String, String> cr : classRows) {
            ClassSpec cs = new ClassSpec();
            cs.name = val(cr, "class_name");
            cs.students = val(cr, "student_count");
            cs.room = val(cr, "home_room");
            cs.split = val(cr, "split_into_batches");
            if (cs.name.isEmpty()) continue;

            String key = cs.name.toLowerCase();
            if (dbClassNames.contains(key)) {
                report.skipped.add(cs.name + ": already exists in the database, left untouched");
                continue;
            }

            List<String> errs = new ArrayList<>();
            List<String> warns = new ArrayList<>();
            PlannedClass pc = new PlannedClass();
            pc.name = cs.name;

            pc.students = parsePositive(cs.students);
            if (pc.students <= 0) errs.add("student_count missing or invalid");

            pc.room = findRoom(rooms, cs.room);
            if (pc.room == null) {
                errs.add(cs.room.isEmpty() ? "home_room missing"
                        : "home_room '" + cs.room + "' not found among database rooms");
            }

            if (!labs.isEmpty() && pc.students > 0) {
                ClassGroup probe = new ClassGroup();
                probe.setStudentCount(pc.students);
                pc.split = probe.needsBatchSplit(labs.get(0).getCapacity());
                if (!cs.split.isEmpty() && cs.split.equalsIgnoreCase("Y") != pc.split) {
                    warns.add("split_into_batches says " + cs.split + " but the engine rule (student count vs lab capacity) gives "
                            + (pc.split ? "Y" : "N") + "; engine rule used");
                }
            }

            List<Map<String, String>> rows = byClass.getOrDefault(key, Collections.<Map<String, String>>emptyList());
            if (rows.isEmpty()) errs.add("no assignment rows with include = Y");

            Map<String, PlannedSubject> subjects = new LinkedHashMap<>();

            for (Map<String, String> r : rows) {
                String where = "row " + val(r, "_row");
                String code = val(r, "subject_code");
                String sname = val(r, "subject_name");
                if (code.isEmpty()) {
                    errs.add(where + ": subject_code blank (" + sname + ")");
                    continue;
                }

                Subject.Type type;
                try {
                    type = Subject.Type.valueOf(val(r, "type").toUpperCase());
                } catch (IllegalArgumentException e) {
                    errs.add(where + ": " + code + " type must be THEORY or LAB");
                    continue;
                }
                int weekly = parsePositive(val(r, "weekly_hours"));
                int session = parsePositive(val(r, "session_length"));
                if (weekly <= 0) { errs.add(where + ": " + code + " weekly_hours blank or invalid"); continue; }
                if (session <= 0) { errs.add(where + ": " + code + " session_length blank or invalid"); continue; }
                if (type == Subject.Type.LAB && weekly % session != 0) {
                    errs.add(where + ": " + code + " lab weekly_hours must be a multiple of session_length");
                    continue;
                }

                String tname = val(r, "teacher");
                TeacherSpec ts = teachersByName.get(tname.toLowerCase());
                if (ts == null) { errs.add(where + ": teacher '" + tname + "' not in Teachers sheet"); continue; }
                if (ts.email.isEmpty() || !ts.email.contains("@")) {
                    errs.add(where + ": teacher '" + tname + "' has no valid email");
                    continue;
                }

                String batch = val(r, "batch").toUpperCase();
                boolean splitLab = (type == Subject.Type.LAB && pc.split);
                if (splitLab && !batch.equals("A") && !batch.equals("B")) {
                    errs.add(where + ": " + code + " is a lab of a split class, batch must be A or B");
                    continue;
                }

                String ck = code.toLowerCase();
                PlannedSubject ps = subjects.get(ck);
                if (ps == null) {
                    ps = new PlannedSubject();
                    ps.code = code;
                    ps.name = sname;
                    ps.type = type;
                    ps.weekly = weekly;
                    ps.session = session;
                    ps.existing = dbSubjects.get(ck);
                    if (ps.existing != null) {
                        if (ps.existing.isLab() != (type == Subject.Type.LAB)) {
                            errs.add(where + ": " + code + " is " + (ps.existing.isLab() ? "LAB" : "THEORY") + " in the database");
                        } else if (ps.existing.getWeeklyHours() != weekly) {
                            warns.add(code + ": template weekly_hours " + weekly + " but database has "
                                    + ps.existing.getWeeklyHours() + " (database value kept)");
                        }
                    } else {
                        PlannedSubject earlier = importSubjects.get(ck);
                        if (earlier != null && (earlier.type != type || earlier.weekly != weekly || earlier.session != session)) {
                            errs.add(where + ": " + code + " differs from the same subject in class " + earlier.firstClass
                                    + " (type, weekly_hours and session_length must match, hours are global per subject)");
                        }
                    }
                    subjects.put(ck, ps);
                } else if (ps.type != type || ps.weekly != weekly || ps.session != session) {
                    errs.add(where + ": " + code + " has conflicting type/hours on different rows");
                }

                if (splitLab) {
                    boolean dup = false;
                    for (LabAssign x : ps.labAssigns) if (x.batch.equals(batch)) dup = true;
                    if (dup) {
                        warns.add(where + ": " + code + " already has a teacher for batch " + batch + ", extra row ignored");
                    } else {
                        LabAssign la = new LabAssign();
                        la.batch = batch;
                        la.teacher = ts;
                        ps.labAssigns.add(la);
                    }
                    if (ps.tscTeacher == null) ps.tscTeacher = ts;
                } else if (ps.tscTeacher == null) {
                    ps.tscTeacher = ts;
                } else if (!ps.tscTeacher.email.equalsIgnoreCase(ts.email)) {
                    warns.add(where + ": " + code + " lists a second teacher (" + ts.name + "); only "
                            + ps.tscTeacher.name + " is used (one teacher per subject per class)");
                }
            }

            // every lab of a split class must have a teacher for BOTH batches
            for (PlannedSubject ps : subjects.values()) {
                if (ps.type == Subject.Type.LAB && pc.split) {
                    boolean hasA = false, hasB = false;
                    for (LabAssign la : ps.labAssigns) {
                        if (la.batch.equals("A")) hasA = true;
                        if (la.batch.equals("B")) hasB = true;
                    }
                    if (!hasA || !hasB) errs.add(ps.code + " (lab) needs a teacher row for both batch A and batch B");
                }
            }

            if (!errs.isEmpty()) {
                report.skipped.add(cs.name + ": " + summarize(errs));
                continue;
            }

            for (PlannedSubject ps : subjects.values()) {
                pc.subjects.add(ps);
                if (ps.existing == null && !importSubjects.containsKey(ps.code.toLowerCase())) {
                    ps.firstClass = cs.name;
                    importSubjects.put(ps.code.toLowerCase(), ps);
                }
            }
            for (String w : warns) report.warnings.add(cs.name + ": " + w);
            report.plan.add(pc);
        }

        return report;
    }

    // ------------------------------------------------------------------
    // Phase 2: execute (writes to the database)
    // ------------------------------------------------------------------

    public void execute(Report report) throws SQLException {
        Map<String, Subject> subjectByCode = new HashMap<>();
        for (Subject s : subjectDAO.findAll()) subjectByCode.put(s.getSubjectCode().toLowerCase(), s);
        Map<String, Teacher> teacherByEmail = new HashMap<>();

        for (PlannedClass pc : report.plan) {
            ClassGroup cg = new ClassGroup();
            cg.setClassName(pc.name);
            cg.setStudentCount(pc.students);
            cg.setHomeRoom(pc.room);
            classGroupDAO.save(cg);

            Batch batchA = null;
            Batch batchB = null;
            if (pc.split) {
                int half = pc.students / 2;
                batchA = new Batch();
                batchA.setClassGroup(cg);
                batchA.setBatchName("A");
                batchA.setStudentCount(half);
                batchDAO.save(batchA);

                batchB = new Batch();
                batchB.setClassGroup(cg);
                batchB.setBatchName("B");
                batchB.setStudentCount(pc.students - half);
                batchDAO.save(batchB);
            }

            for (PlannedSubject ps : pc.subjects) {
                Subject subject = subjectByCode.get(ps.code.toLowerCase());
                if (subject == null) {
                    subject = new Subject();
                    subject.setSubjectCode(ps.code);
                    subject.setSubjectName(ps.name);
                    subject.setType(ps.type);
                    subject.setWeeklyHours(ps.weekly);
                    subject.setSessionLength(ps.session);
                    subjectDAO.save(subject);
                    subjectByCode.put(ps.code.toLowerCase(), subject);
                }

                TeacherSubjectClass tsc = new TeacherSubjectClass();
                tsc.setTeacher(resolveTeacher(ps.tscTeacher, teacherByEmail));
                tsc.setSubject(subject);
                tsc.setClassGroup(cg);
                tscDAO.save(tsc);

                for (LabAssign la : ps.labAssigns) {
                    BatchAssignment ba = new BatchAssignment();
                    ba.setBatch("A".equals(la.batch) ? batchA : batchB);
                    ba.setSubject(subject);
                    ba.setTeacher(resolveTeacher(la.teacher, teacherByEmail));
                    batchAssignmentDAO.save(ba);
                }
            }
        }
    }

    /** Finds a teacher by email, or creates one (password = emailprefix@asiet123, SHA-256 hashed). */
    private Teacher resolveTeacher(TeacherSpec spec, Map<String, Teacher> cache) throws SQLException {
        String key = spec.email.toLowerCase();
        Teacher t = cache.get(key);
        if (t == null) t = teacherDAO.findByEmail(spec.email);
        if (t == null) {
            t = new Teacher();
            t.setName(spec.name);
            t.setEmail(spec.email);
            String prefix = spec.email.substring(0, spec.email.indexOf('@'));
            t.setPasswordHash(PasswordUtil.sha256(prefix + "@asiet123"));
            t.setMaxWeeklyHours(spec.maxHours);
            teacherDAO.save(t);
        }
        cache.put(key, t);
        return t;
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private Sheet requireSheet(Workbook wb, String name) {
        Sheet s = wb.getSheet(name);
        if (s == null) throw new IllegalArgumentException("Sheet '" + name + "' not found in the workbook");
        return s;
    }

    /** Reads a sheet into rows keyed by the first word of each header (lowercase). Blank rows are skipped. */
    private List<Map<String, String>> readRows(Sheet sheet) {
        DataFormatter fmt = new DataFormatter();
        List<Map<String, String>> out = new ArrayList<>();
        Row header = sheet.getRow(sheet.getFirstRowNum());
        if (header == null) return out;

        List<String> keys = new ArrayList<>();
        for (int c = 0; c < header.getLastCellNum(); c++) {
            Cell cell = header.getCell(c);
            String text = (cell == null) ? "" : fmt.formatCellValue(cell).trim().toLowerCase();
            keys.add(text.isEmpty() ? "" : text.split("\\s+")[0]);
        }

        for (int r = sheet.getFirstRowNum() + 1; r <= sheet.getLastRowNum(); r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;
            Map<String, String> m = new HashMap<>();
            boolean any = false;
            for (int c = 0; c < keys.size(); c++) {
                if (keys.get(c).isEmpty()) continue;
                Cell cell = row.getCell(c);
                String v = (cell == null) ? "" : fmt.formatCellValue(cell).trim();
                if (!v.isEmpty()) any = true;
                m.put(keys.get(c), v);
            }
            if (any) {
                m.put("_row", String.valueOf(r + 1));
                out.add(m);
            }
        }
        return out;
    }

    private static String val(Map<String, String> row, String key) {
        String v = row.get(key);
        return v == null ? "" : v.trim();
    }

    /** Returns the positive integer in the text, or -1 if blank/invalid. */
    private static int parsePositive(String text) {
        try {
            int v = Integer.parseInt(text.trim());
            return v > 0 ? v : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static Room findRoom(List<Room> rooms, String name) {
        if (name == null || name.trim().isEmpty()) return null;
        for (Room r : rooms) {
            if (r.getRoomName().equalsIgnoreCase(name.trim())) return r;
        }
        return null;
    }

    private static String summarize(List<String> errs) {
        int shown = Math.min(6, errs.size());
        String s = String.join("; ", errs.subList(0, shown));
        if (errs.size() > shown) s += " (+" + (errs.size() - shown) + " more)";
        return s;
    }
}