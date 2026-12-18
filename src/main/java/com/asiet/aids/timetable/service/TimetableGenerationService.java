package com.asiet.aids.timetable.service;

import com.asiet.aids.timetable.dao.*;
import com.asiet.aids.timetable.exception.SchedulingException;
import com.asiet.aids.timetable.model.*;

import java.sql.SQLException;
import java.util.*;

public class TimetableGenerationService {

    private final SlotDAO slotDAO = new SlotDAO();
    private final RoomDAO roomDAO = new RoomDAO();
    private final BatchDAO batchDAO = new BatchDAO();
    private final TeacherSubjectClassDAO tscDAO = new TeacherSubjectClassDAO();
    private final BatchAssignmentDAO batchAssignmentDAO = new BatchAssignmentDAO();
    private final TimetableEntryDAO entryDAO = new TimetableEntryDAO();
    private final ReservedPeriodDAO reservedPeriodDAO = new ReservedPeriodDAO();

    private int labSessionCounter = 0;
    private static final long SEARCH_LIMIT_SECONDS = 30;
    private long deadlineNanos;
    private boolean timedOut;
    // slots of the class being generated that are reserved (Minor/Honor/Remedial, electives...): never used
    private Set<Integer> reservedSlotIds = new HashSet<>();

    public void generateForClass(ClassGroup classGroup) throws SQLException, SchedulingException {
        entryDAO.deleteByClassId(classGroup.getClassId());
        generateForClassInternal(classGroup);
    }

    public void generateForAllClasses(List<ClassGroup> allClasses) throws SQLException, SchedulingException {
        entryDAO.deleteAll();
        labSessionCounter = 0;
        for (ClassGroup classGroup : allClasses) {
            generateForClassInternal(classGroup);
        }
    }

    private void checkFeasibility(List<SessionUnit> tasks, List<TimetableEntry> placed,
                                  List<Slot> allSlots, ClassGroup classGroup) throws SchedulingException {
        int theory = 0;
        Map<Integer, Integer> need = new HashMap<>();
        Map<Integer, Teacher> teachers = new HashMap<>();
        for (SessionUnit t : tasks) {
            if (!t.isLab) theory++;
            // every teacher of a (co-taught) block is busy for the whole block
            for (Teacher teacher : t.teachers) {
                int id = teacher.getTeacherId();
                need.merge(id, t.blockLength, Integer::sum);
                teachers.put(id, teacher);
            }
        }

        // periods the class itself needs: theory plus lab (batches of a split class run in parallel,
        // so only the busiest batch counts)
        Map<Integer, Integer> labPerBatch = new HashMap<>();
        for (SessionUnit t : tasks) {
            if (t.isLab) labPerBatch.merge(t.batch == null ? 0 : t.batch.getBatchId(), t.blockLength, Integer::sum);
        }
        int labPeriods = 0;
        for (int v : labPerBatch.values()) labPeriods = Math.max(labPeriods, v);

        int available = allSlots.size() - reservedSlotIds.size();
        if (theory + labPeriods > available) {
            throw new SchedulingException(classGroup.getClassName() + " needs " + (theory + labPeriods)
                    + " periods (" + theory + " theory + " + labPeriods + " lab) but only " + available
                    + " are available (" + allSlots.size() + " minus " + reservedSlotIds.size()
                    + " reserved). Check the weekly hours or the reserved periods.");
        }

        int roomId = classGroup.getHomeRoom().getRoomId();
        Set<Integer> roomBusy = new HashSet<>();
        for (TimetableEntry e : placed) {
            if (e.getRoom().getRoomId() == roomId) roomBusy.add(e.getSlot().getSlotId());
        }
        int roomFree = 0;
        for (Slot slot : allSlots) {
            if (!roomBusy.contains(slot.getSlotId()) && !reservedSlotIds.contains(slot.getSlotId())) roomFree++;
        }
        if (theory > roomFree) {
            throw new SchedulingException("Home room " + classGroup.getHomeRoom().getRoomName() + " has only "
                    + roomFree + " free periods but " + classGroup.getClassName() + " needs " + theory
                    + " theory periods. Give the class its own home room.");
        }

        for (Map.Entry<Integer, Integer> en : need.entrySet()) {
            Teacher t = teachers.get(en.getKey());
            Set<Integer> busy = new HashSet<>();
            int booked = 0;
            for (TimetableEntry e : placed) {
                if (e.getTeacher().getTeacherId() == t.getTeacherId()) {
                    booked++;
                    busy.add(e.getSlot().getSlotId());
                }
            }
            int free = allSlots.size() - busy.size();
            if (en.getValue() > free) {
                throw new SchedulingException("Teacher " + t.getName() + " has only " + free
                        + " free periods but needs " + en.getValue() + " for " + classGroup.getClassName() + ".");
            }
            if (booked + en.getValue() > t.getMaxWeeklyHours()) {
                throw new SchedulingException("Teacher " + t.getName() + " would exceed the weekly limit ("
                        + booked + " already booked + " + en.getValue() + " needed > " + t.getMaxWeeklyHours() + ").");
            }
        }
    }

    private void generateForClassInternal(ClassGroup classGroup) throws SQLException, SchedulingException {
        List<Slot> allSlots = slotDAO.findAll();
        List<TeacherSubjectClass> assignments = tscDAO.findByClassId(classGroup.getClassId());
        List<Room> allLabs = roomDAO.findByType(Room.Type.LAB);
        reservedSlotIds = new HashSet<>(reservedPeriodDAO.findByClassId(classGroup.getClassId()).keySet());

        List<SessionUnit> tasks = buildTasks(classGroup, assignments, allLabs);
        tasks.sort(Comparator.comparing(t -> t.isLab ? 0 : 1));

        List<TimetableEntry> placed = new ArrayList<>(entryDAO.findAllExceptClass(classGroup.getClassId()));
        int lockedCount = placed.size();

        checkFeasibility(tasks, placed, allSlots, classGroup);

        timedOut = false;
        deadlineNanos = System.nanoTime() + SEARCH_LIMIT_SECONDS * 1_000_000_000L;
        boolean success = backtrack(tasks, 0, placed, allSlots, allLabs, classGroup);

        if (!success) {
            throw new SchedulingException(timedOut
                    ? "Stopped after " + SEARCH_LIMIT_SECONDS + " seconds without a timetable for " + classGroup.getClassName()
                      + ". Constraints are too tight: check weekly hours, teacher limits and shared rooms."
                    : "Could not generate a complete timetable for " + classGroup.getClassName()
                      + " - no arrangement satisfies all constraints, even with backtracking.");
        }

        for (int i = lockedCount; i < placed.size(); i++) {
            entryDAO.save(placed.get(i));
        }
    }

    private static class SessionUnit {
        Subject subject;
        Teacher teacher;          // lead teacher (first of the team)
        List<Teacher> teachers;   // everyone present for the whole block; lead first
        Batch batch;
        boolean isLab;
        int blockLength;
    }

    private List<SessionUnit> buildTasks(ClassGroup classGroup, List<TeacherSubjectClass> assignments,
                                          List<Room> allLabs) throws SQLException {
        List<SessionUnit> tasks = new ArrayList<>();

        for (TeacherSubjectClass assignment : assignments) {
            Subject subject = assignment.getSubject();

            if (!subject.isLab()) {
                int sessionsNeeded = subject.getWeeklyHours();
                for (int i = 0; i < sessionsNeeded; i++) {
                    SessionUnit unit = new SessionUnit();
                    unit.subject = subject;
                    unit.teacher = assignment.getTeacher();
                    unit.teachers = List.of(unit.teacher);
                    unit.isLab = false;
                    unit.blockLength = 1;
                    tasks.add(unit);
                }
            } else {
                int sessionLength = subject.getSessionLength();
                int sessionsNeeded = subject.getWeeklyHours() / sessionLength;

                boolean splitIntoBatches = !allLabs.isEmpty()
                        && classGroup.needsBatchSplit(allLabs.get(0).getCapacity());

                if (splitIntoBatches) {
                    List<Batch> batches = batchDAO.findByClassId(classGroup.getClassId());
                    for (Batch batch : batches) {
                        // all teachers listed for this batch + subject form ONE team that attends every block
                        List<Teacher> team = new ArrayList<>();
                        for (BatchAssignment ba : batchAssignmentDAO.findByBatchId(batch.getBatchId())) {
                            if (ba.getSubject().getSubjectId() != subject.getSubjectId()) continue;
                            boolean already = false;
                            for (Teacher t : team) {
                                if (t.getTeacherId() == ba.getTeacher().getTeacherId()) already = true;
                            }
                            if (!already) team.add(ba.getTeacher());
                        }
                        if (team.isEmpty()) continue;
                        for (int i = 0; i < sessionsNeeded; i++) {
                            SessionUnit unit = new SessionUnit();
                            unit.subject = subject;
                            unit.teacher = team.get(0);
                            unit.teachers = team;
                            unit.batch = batch;
                            unit.isLab = true;
                            unit.blockLength = sessionLength;
                            tasks.add(unit);
                        }
                    }
                } else {
                    // whole class in one lab group. The lead teacher comes from teacher_subject_class
                    // (one row per class + subject); co-teachers come from batch_assignment rows
                    // of the class's batches for this subject.
                    List<Teacher> team = new ArrayList<>();
                    team.add(assignment.getTeacher());
                    for (Batch batch : batchDAO.findByClassId(classGroup.getClassId())) {
                        for (BatchAssignment ba : batchAssignmentDAO.findByBatchId(batch.getBatchId())) {
                            if (ba.getSubject().getSubjectId() != subject.getSubjectId()) continue;
                            boolean already = false;
                            for (Teacher t : team) {
                                if (t.getTeacherId() == ba.getTeacher().getTeacherId()) already = true;
                            }
                            if (!already) team.add(ba.getTeacher());
                        }
                    }
                    for (int i = 0; i < sessionsNeeded; i++) {
                        SessionUnit unit = new SessionUnit();
                        unit.subject = subject;
                        unit.teacher = team.get(0);
                        unit.teachers = team;
                        unit.isLab = true;
                        unit.blockLength = sessionLength;
                        tasks.add(unit);
                    }
                }
            }
        }
        return tasks;
    }

    private boolean backtrack(List<SessionUnit> tasks, int index, List<TimetableEntry> placed,
                               List<Slot> allSlots, List<Room> allLabs, ClassGroup classGroup) {

        if (index == tasks.size()) return true;
        if (System.nanoTime() > deadlineNanos) { timedOut = true; return false; }

        SessionUnit task = tasks.get(index);

        if (!task.isLab) {
            List<Slot> orderedSlots = orderSlotsByBusyness(allSlots, placed, classGroup);
            for (Slot slot : orderedSlots) {
                if (reservedSlotIds.contains(slot.getSlotId())) continue;
                if (canPlaceTheory(placed, classGroup, task, slot)) {
                    TimetableEntry entry = new TimetableEntry(
                            slot, classGroup, task.subject, task.teacher, classGroup.getHomeRoom(), null, null
                    );
                    placed.add(entry);
                    if (backtrack(tasks, index + 1, placed, allSlots, allLabs, classGroup)) return true;
                    placed.remove(placed.size() - 1);
                }
            }
            return false;
        } else {
            for (int startIndex = 0; startIndex <= allSlots.size() - task.blockLength; startIndex++) {
                List<Slot> block = getConsecutiveBlockOnSameDay(allSlots, startIndex, task.blockLength);
                if (block == null) continue;
                boolean touchesReserved = false;
                for (Slot slot : block) {
                    if (reservedSlotIds.contains(slot.getSlotId())) touchesReserved = true;
                }
                if (touchesReserved) continue;

                for (Room lab : allLabs) {
                    if (canPlaceLabBlock(placed, classGroup, task, lab, block)) {
                        int sessionGroup = labSessionCounter++;
                        List<TimetableEntry> blockEntries = new ArrayList<>();
                        for (Slot slot : block) {
                            // one row per teacher of the team: same slot, class, subject, batch, lab room
                            for (Teacher teacher : task.teachers) {
                                blockEntries.add(new TimetableEntry(
                                        slot, classGroup, task.subject, teacher, lab, task.batch, sessionGroup
                                ));
                            }
                        }
                        placed.addAll(blockEntries);

                        if (backtrack(tasks, index + 1, placed, allSlots, allLabs, classGroup)) return true;

                        for (int k = 0; k < blockEntries.size(); k++) {
                            placed.remove(placed.size() - 1);
                        }
                        labSessionCounter--;
                    }
                }
            }
            return false;
        }
    }

    private List<Slot> orderSlotsByBusyness(List<Slot> allSlots, List<TimetableEntry> placed, ClassGroup classGroup) {
        Map<Slot.Day, Integer> dayBusyness = new HashMap<>();
        for (TimetableEntry e : placed) {
            if (e.getClassGroup().getClassId() == classGroup.getClassId()) {
                dayBusyness.merge(e.getSlot().getDay(), 1, Integer::sum);
            }
        }
        List<Slot> ordered = new ArrayList<>(allSlots);
        Collections.shuffle(ordered);
        ordered.sort(Comparator.comparingInt(s -> dayBusyness.getOrDefault(s.getDay(), 0)));
        return ordered;
    }

    private boolean canPlaceTheory(List<TimetableEntry> placed, ClassGroup classGroup, SessionUnit task, Slot slot) {
        int classId = classGroup.getClassId();
        int teacherId = task.teacher.getTeacherId();
        int roomId = classGroup.getHomeRoom().getRoomId();
        int subjectId = task.subject.getSubjectId();

        int teacherWeeklyCount = 0;
        Map<Integer, Integer> sessionsPerSubjectToday = new HashMap<>();

        for (TimetableEntry e : placed) {
            if (e.getSlot().getSlotId() == slot.getSlotId()) {
                if (e.getTeacher().getTeacherId() == teacherId) return false;
                if (e.getRoom().getRoomId() == roomId) return false;
                if (e.getClassGroup().getClassId() == classId) return false;
            }
            if (e.getTeacher().getTeacherId() == teacherId) teacherWeeklyCount++;

            if (e.getClassGroup().getClassId() == classId && e.getSlot().getDay() == slot.getDay()) {
                sessionsPerSubjectToday.merge(e.getSubject().getSubjectId(), 1, Integer::sum);
            }
        }

        if (teacherWeeklyCount >= task.teacher.getMaxWeeklyHours()) return false;

        int thisSubjectToday = sessionsPerSubjectToday.getOrDefault(subjectId, 0);
        if (thisSubjectToday >= 2) return false;

        if (thisSubjectToday == 1) {
            for (Map.Entry<Integer, Integer> e : sessionsPerSubjectToday.entrySet()) {
                if (!e.getKey().equals(subjectId) && e.getValue() >= 2) return false;
            }
        }

        return true;
    }

    private boolean canPlaceLabBlock(List<TimetableEntry> placed, ClassGroup classGroup, SessionUnit task,
                                      Room lab, List<Slot> block) {
        int classId = classGroup.getClassId();

        // weekly limit for every teacher of the team (rows already placed + this block)
        Set<Integer> teamIds = new HashSet<>();
        for (Teacher t : task.teachers) {
            teamIds.add(t.getTeacherId());
            int countSoFar = 0;
            for (TimetableEntry e : placed) {
                if (e.getTeacher().getTeacherId() == t.getTeacherId()) countSoFar++;
            }
            if (countSoFar + block.size() > t.getMaxWeeklyHours()) return false;
        }

        Set<Integer> blockSlotIds = new HashSet<>();
        for (Slot slot : block) blockSlotIds.add(slot.getSlotId());

        // Rotation rule for split classes: the two batches run DIFFERENT lab subjects in the same block,
        // then swap in a later block. If the other batch already has a block of a different subject that
        // this batch has not joined yet, this batch must use exactly that block.
        if (task.batch != null) {
            Set<Integer> mine = new HashSet<>();
            Map<String, Set<Integer>> otherBlocks = new HashMap<>();
            for (TimetableEntry e : placed) {
                if (e.getClassGroup().getClassId() != classId || e.getBatch() == null || !e.getSubject().isLab()) continue;
                if (e.getBatch().getBatchId() == task.batch.getBatchId()) {
                    mine.add(e.getSlot().getSlotId());
                } else if (e.getSubject().getSubjectId() != task.subject.getSubjectId()) {
                    // one lab block per class per day, so batch + subject + day identifies a block
                    String key = e.getBatch().getBatchId() + "-" + e.getSubject().getSubjectId() + "-" + e.getSlot().getDay();
                    otherBlocks.computeIfAbsent(key, k -> new HashSet<>()).add(e.getSlot().getSlotId());
                }
            }
            List<Set<Integer>> joinable = new ArrayList<>();
            for (Set<Integer> b : otherBlocks.values()) {
                if (Collections.disjoint(b, mine)) joinable.add(b);
            }
            if (!joinable.isEmpty() && !joinable.contains(blockSlotIds)) return false;
        }

        for (Slot slot : block) {
            for (TimetableEntry e : placed) {
                if (e.getSlot().getSlotId() != slot.getSlotId()) continue;

                if (teamIds.contains(e.getTeacher().getTeacherId())) return false;
                if (e.getRoom().getRoomId() == lab.getRoomId()) return false;

                if (e.getClassGroup().getClassId() == classId) {
                    // only a different batch's lab may share this slot, and never the same subject
                    boolean otherBatchLab = task.batch != null
                            && e.getBatch() != null
                            && e.getSubject().isLab()
                            && e.getBatch().getBatchId() != task.batch.getBatchId();
                    if (!otherBatchLab) return false;
                    if (e.getSubject().getSubjectId() == task.subject.getSubjectId()) return false;
                }
            }
        }

        // one lab time-block per class per day: any lab entry that day must sit inside this block
        Slot.Day blockDay = block.get(0).getDay();
        for (TimetableEntry e : placed) {
            if (e.getClassGroup().getClassId() == classId
                    && e.getSlot().getDay() == blockDay
                    && e.getSubject().isLab()
                    && !blockSlotIds.contains(e.getSlot().getSlotId())) {
                return false;
            }
        }

        return true;
    }

    private List<Slot> getConsecutiveBlockOnSameDay(List<Slot> allSlots, int startIndex, int length) {
        Slot first = allSlots.get(startIndex);
        List<Slot> block = new ArrayList<>();
        for (int i = 0; i < length; i++) {
            Slot current = allSlots.get(startIndex + i);
            if (current.getDay() != first.getDay()) return null;
            block.add(current);
        }
        return block;
    }
}