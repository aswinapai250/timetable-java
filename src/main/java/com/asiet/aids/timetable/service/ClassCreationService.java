package com.asiet.aids.timetable.service;

import com.asiet.aids.timetable.dao.BatchAssignmentDAO;
import com.asiet.aids.timetable.dao.BatchDAO;
import com.asiet.aids.timetable.dao.ClassGroupDAO;
import com.asiet.aids.timetable.dao.RoomDAO;
import com.asiet.aids.timetable.dao.SubjectDAO;
import com.asiet.aids.timetable.dao.TeacherDAO;
import com.asiet.aids.timetable.dao.TeacherSubjectClassDAO;
import com.asiet.aids.timetable.model.Batch;
import com.asiet.aids.timetable.model.BatchAssignment;
import com.asiet.aids.timetable.model.ClassGroup;
import com.asiet.aids.timetable.model.Room;
import com.asiet.aids.timetable.model.Subject;
import com.asiet.aids.timetable.model.Teacher;
import com.asiet.aids.timetable.model.TeacherSubjectClass;
import com.asiet.aids.timetable.util.DBConnection;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Creates one class (in the active term) with its home room, batches, subjects and teacher teams.
 *
 * Rules it applies:
 *  - the home room is a classroom named after the class (reused if it already exists);
 *  - a class with more students than one lab holds is split into batches A and B;
 *  - a lab subject has a TEAM of teachers; the first is the lead (teacher_subject_class), and every
 *    team member is attended by the batches through batch_assignment rows;
 *  - a theory subject has exactly one teacher;
 *  - if anything fails after the class row exists, the half-created class is removed again.
 */
public class ClassCreationService {

    public static final int DEFAULT_MAX_WEEKLY_HOURS = 20;

    /** One subject of the class and the team that teaches it. */
    public static class SubjectSpec {
        public Subject existingSubject;          // picked from the catalog, or null for a new subject
        public String newCode;
        public String newName;
        public Subject.Type newType;
        public int newWeeklyHours;
        public int newSessionLength;
        public List<Teacher> team = new ArrayList<>();   // lead first; new teachers have teacherId 0

        boolean isExisting() {
            return existingSubject != null;
        }

        boolean isLab() {
            return isExisting() ? existingSubject.isLab() : newType == Subject.Type.LAB;
        }

        String label() {
            return isExisting() ? existingSubject.getSubjectCode() : newCode;
        }
    }

    private final RoomDAO roomDAO = new RoomDAO();
    private final SubjectDAO subjectDAO = new SubjectDAO();
    private final TeacherDAO teacherDAO = new TeacherDAO();
    private final ClassGroupDAO classGroupDAO = new ClassGroupDAO();
    private final BatchDAO batchDAO = new BatchDAO();
    private final BatchAssignmentDAO batchAssignmentDAO = new BatchAssignmentDAO();
    private final TeacherSubjectClassDAO tscDAO = new TeacherSubjectClassDAO();

    /**
     * Validates everything first (IllegalArgumentException with a readable message), then saves.
     * On a database failure the half-created class is removed and the SQLException is rethrown.
     */
    public ClassGroup create(String className, int studentCount, List<SubjectSpec> specs) throws SQLException {
        className = className == null ? "" : className.trim();
        List<Room> labs = roomDAO.findByType(Room.Type.LAB);
        validate(className, studentCount, specs, labs);

        ClassGroup probe = new ClassGroup();
        probe.setStudentCount(studentCount);
        boolean needsSplit = !labs.isEmpty() && probe.needsBatchSplit(labs.get(0).getCapacity());

        saveNewTeachers(specs);
        Room room = findOrCreateClassroom(className, studentCount);

        ClassGroup classGroup = new ClassGroup();
        classGroup.setClassName(className);
        classGroup.setStudentCount(studentCount);
        classGroup.setHomeRoom(room);
        classGroupDAO.save(classGroup);

        try {
            Batch batchA = null;
            Batch batchB = null;
            Batch batchAll = null;
            if (needsSplit) {
                int half = studentCount / 2;
                batchA = newBatch(classGroup, "A", half);
                batchB = newBatch(classGroup, "B", studentCount - half);
            }

            for (SubjectSpec spec : specs) {
                Subject subject = resolveSubject(spec);
                Teacher lead = spec.team.get(0);

                TeacherSubjectClass tsc = new TeacherSubjectClass();
                tsc.setTeacher(lead);
                tsc.setSubject(subject);
                tsc.setClassGroup(classGroup);
                tscDAO.save(tsc);

                if (!subject.isLab()) continue;

                if (needsSplit) {
                    // every teacher of the team is present for both batches' blocks
                    for (Batch batch : new Batch[]{batchA, batchB}) {
                        for (Teacher t : spec.team) {
                            saveAssignment(batch, subject, t);
                        }
                    }
                } else if (spec.team.size() > 1) {
                    // whole class in one lab group: co-teachers hang off a single "All" batch
                    if (batchAll == null) batchAll = newBatch(classGroup, "All", studentCount);
                    for (int i = 1; i < spec.team.size(); i++) {
                        saveAssignment(batchAll, subject, spec.team.get(i));
                    }
                }
            }
        } catch (SQLException | RuntimeException e) {
            boolean cleaned = rollbackClass(classGroup.getClassId());
            if (e instanceof SQLException) {
                String extra = cleaned ? " Nothing was saved for this class."
                        : " Cleanup also failed: delete class '" + className + "' by hand before trying again.";
                throw new SQLException(e.getMessage() + extra, e);
            }
            throw (RuntimeException) e;
        }
        return classGroup;
    }

    // ---------------- validation ----------------

    private void validate(String className, int studentCount, List<SubjectSpec> specs, List<Room> labs)
            throws SQLException {
        if (className.isEmpty()) throw new IllegalArgumentException("Class name is required.");
        if (studentCount <= 0) throw new IllegalArgumentException("Total students must be a positive number.");
        if (specs == null || specs.isEmpty()) throw new IllegalArgumentException("Add at least one subject.");
        if (classGroupDAO.findByName(className) != null) {
            throw new IllegalArgumentException("Class '" + className + "' already exists in the active term.");
        }

        Set<String> catalogCodes = new HashSet<>();
        for (Subject s : subjectDAO.findAll()) {
            catalogCodes.add(s.getSubjectCode().trim().toLowerCase());
        }

        Set<String> seenInThisClass = new HashSet<>();
        boolean anyLab = false;

        for (SubjectSpec spec : specs) {
            if (spec.team == null || spec.team.isEmpty()) {
                throw new IllegalArgumentException("Every subject needs at least one teacher"
                        + (spec.label() == null || spec.label().isEmpty() ? "." : " (" + spec.label() + ")."));
            }

            String key;
            if (spec.isExisting()) {
                key = "id:" + spec.existingSubject.getSubjectId();
            } else {
                String code = spec.newCode == null ? "" : spec.newCode.trim();
                String name = spec.newName == null ? "" : spec.newName.trim();
                if (code.isEmpty() || name.isEmpty()) {
                    throw new IllegalArgumentException("A new subject needs both a code and a name.");
                }
                if (catalogCodes.contains(code.toLowerCase())) {
                    throw new IllegalArgumentException("Subject code " + code
                            + " already exists. Pick it from the list instead of creating it again.");
                }
                if (spec.newType == null) {
                    throw new IllegalArgumentException("New subject " + code + " needs a type.");
                }
                if (spec.newWeeklyHours <= 0) {
                    throw new IllegalArgumentException("New subject " + code + " needs weekly hours above 0.");
                }
                if (spec.newType == Subject.Type.LAB) {
                    if (spec.newSessionLength <= 0) {
                        throw new IllegalArgumentException("New lab " + code + " needs a session length above 0.");
                    }
                    if (spec.newWeeklyHours % spec.newSessionLength != 0) {
                        throw new IllegalArgumentException("Lab " + code + ": weekly hours (" + spec.newWeeklyHours
                                + ") must be a multiple of the session length (" + spec.newSessionLength + ").");
                    }
                }
                key = "code:" + code.toLowerCase();
            }

            if (!seenInThisClass.add(key)) {
                throw new IllegalArgumentException("Subject " + spec.label() + " is listed twice for this class.");
            }

            if (spec.isLab()) {
                anyLab = true;
            } else if (spec.team.size() > 1) {
                throw new IllegalArgumentException("Theory subject " + spec.label()
                        + " takes one teacher. Only labs have teacher teams.");
            }
        }

        if (anyLab && labs.isEmpty()) {
            throw new IllegalArgumentException("This class has a lab subject but no lab rooms exist yet.");
        }
    }

    // ---------------- saving helpers ----------------

    private void saveNewTeachers(List<SubjectSpec> specs) throws SQLException {
        Set<String> usedEmails = new HashSet<>();
        for (Teacher t : teacherDAO.findAll()) {
            if (t.getEmail() != null) usedEmails.add(t.getEmail().toLowerCase());
        }
        for (SubjectSpec spec : specs) {
            for (Teacher t : spec.team) {
                if (t.getTeacherId() != 0) continue;     // already saved (existing, or created earlier in this call)
                String email = uniqueEmail(t.getName(), usedEmails);
                usedEmails.add(email);
                t.setEmail(email);
                t.setPasswordHash(sha256Hex(email.substring(0, email.indexOf('@')) + "@asiet123"));
                t.setMaxWeeklyHours(DEFAULT_MAX_WEEKLY_HOURS);
                teacherDAO.save(t);
            }
        }
    }

    /** e.g. "Siva Sankari M N" becomes siva.sankari.m.n@placeholder.edu (a number is added on a clash). */
    static String uniqueEmail(String name, Set<String> usedEmails) {
        String base = name.toLowerCase().replaceAll("[^a-z0-9]+", ".").replaceAll("^\\.+|\\.+$", "");
        if (base.isEmpty()) base = "teacher";
        String email = base + "@placeholder.edu";
        int n = 2;
        while (usedEmails.contains(email)) {
            email = base + n + "@placeholder.edu";
            n++;
        }
        return email;
    }

    static String sha256Hex(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : digest) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private Room findOrCreateClassroom(String className, int studentCount) throws SQLException {
        for (Room r : roomDAO.findByType(Room.Type.CLASSROOM)) {
            if (className.equalsIgnoreCase(r.getRoomName())) return r;
        }
        Room room = new Room();
        room.setRoomName(className);
        room.setType(Room.Type.CLASSROOM);
        room.setCapacity(Math.max(studentCount, 1));
        roomDAO.save(room);
        return room;
    }

    private Batch newBatch(ClassGroup classGroup, String name, int count) throws SQLException {
        Batch batch = new Batch();
        batch.setClassGroup(classGroup);
        batch.setBatchName(name);
        batch.setStudentCount(count);
        batchDAO.save(batch);
        return batch;
    }

    private void saveAssignment(Batch batch, Subject subject, Teacher teacher) throws SQLException {
        BatchAssignment ba = new BatchAssignment();
        ba.setBatch(batch);
        ba.setSubject(subject);
        ba.setTeacher(teacher);
        batchAssignmentDAO.save(ba);
    }

    private Subject resolveSubject(SubjectSpec spec) throws SQLException {
        if (spec.isExisting()) return spec.existingSubject;
        Subject subject = new Subject();
        subject.setSubjectCode(spec.newCode.trim());
        subject.setSubjectName(spec.newName.trim());
        subject.setType(spec.newType);
        subject.setWeeklyHours(spec.newWeeklyHours);
        subject.setSessionLength(spec.newType == Subject.Type.LAB ? spec.newSessionLength : 1);
        subjectDAO.save(subject);
        return subject;
    }

    /** Removes a half-created class (children first). Returns false if the cleanup itself failed. */
    protected boolean rollbackClass(int classId) {
        String[] statements = {
                "DELETE FROM timetable_entry WHERE class_id = ?",
                "DELETE FROM batch_assignment WHERE batch_id IN (SELECT batch_id FROM batch WHERE class_id = ?)",
                "DELETE FROM teacher_subject_class WHERE class_id = ?",
                "DELETE FROM batch WHERE class_id = ?",
                "DELETE FROM `class` WHERE class_id = ?"
        };
        try (Connection conn = DBConnection.getConnection()) {
            for (String sql : statements) {
                try (PreparedStatement stmt = conn.prepareStatement(sql)) {
                    stmt.setInt(1, classId);
                    stmt.executeUpdate();
                }
            }
            return true;
        } catch (SQLException e) {
            return false;
        }
    }
}