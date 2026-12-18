package com.asiet.aids.timetable.ui;

import com.asiet.aids.timetable.dao.SubjectDAO;
import com.asiet.aids.timetable.dao.TeacherDAO;
import com.asiet.aids.timetable.dao.TermDAO;
import com.asiet.aids.timetable.model.Subject;
import com.asiet.aids.timetable.model.Teacher;
import com.asiet.aids.timetable.model.Term;
import com.asiet.aids.timetable.service.ClassCreationService;
import com.asiet.aids.timetable.service.ClassCreationService.SubjectSpec;
import com.asiet.aids.timetable.service.TeacherMatcher;

import javax.swing.*;
import java.awt.*;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Dialog for adding a brand-new class to the ACTIVE term.
 *
 * You type the class name and student count and list the class's subjects. Each subject is picked from
 * the catalog or typed in as new, and gets its teachers: one name for a theory subject, one or more
 * (comma separated, lead first) for a lab. The home room is created automatically from the class name.
 * Teachers are matched by name against existing teachers and you confirm each match.
 * Everything is checked before anything is saved, and a failed save removes the half-created class.
 */
public class AddClassDialog extends JDialog {

    private final SubjectDAO subjectDAO = new SubjectDAO();
    private final TeacherDAO teacherDAO = new TeacherDAO();
    private final ClassCreationService creationService = new ClassCreationService();

    private JTextField classNameField;
    private JTextField studentCountField;

    private JPanel subjectRowsPanel;
    private final List<SubjectRow> subjectRows = new ArrayList<>();

    private List<Subject> existingSubjects;
    private Term activeTerm;

    private boolean saved = false;

    public AddClassDialog(Frame owner) {
        super(owner, "Add New Class", true);
        loadReferenceData();
        buildUI();
        pack();
        setLocationRelativeTo(owner);
    }

    public boolean isSaved() {
        return saved;
    }

    private void loadReferenceData() {
        try {
            existingSubjects = subjectDAO.findAll();
            activeTerm = new TermDAO().findActive();
        } catch (SQLException e) {
            existingSubjects = new ArrayList<>();
            JOptionPane.showMessageDialog(this,
                    "Could not load subjects or the active term: " + e.getMessage(),
                    "Load Error", JOptionPane.ERROR_MESSAGE);
        }
    }

    private void buildUI() {
        setLayout(new BorderLayout(8, 8));

        JPanel topPanel = new JPanel(new GridBagLayout());
        GridBagConstraints gc = new GridBagConstraints();
        gc.insets = new Insets(4, 4, 4, 4);
        gc.fill = GridBagConstraints.HORIZONTAL;

        int row = 0;

        gc.gridx = 0; gc.gridy = row; topPanel.add(new JLabel("Term:"), gc);
        gc.gridx = 1; gc.gridy = row;
        topPanel.add(new JLabel(activeTerm == null ? "NO ACTIVE TERM" : activeTerm.getTermName()), gc);
        row++;

        gc.gridx = 0; gc.gridy = row; topPanel.add(new JLabel("Class Name:"), gc);
        classNameField = new JTextField(15);
        gc.gridx = 1; gc.gridy = row; topPanel.add(classNameField, gc);
        row++;

        gc.gridx = 0; gc.gridy = row; topPanel.add(new JLabel("Total Students:"), gc);
        studentCountField = new JTextField(15);
        gc.gridx = 1; gc.gridy = row; topPanel.add(studentCountField, gc);
        row++;

        gc.gridx = 0; gc.gridy = row; gc.gridwidth = 2;
        topPanel.add(new JLabel("The classroom is created automatically from the class name."), gc);
        gc.gridwidth = 1;

        add(topPanel, BorderLayout.NORTH);

        subjectRowsPanel = new JPanel();
        subjectRowsPanel.setLayout(new BoxLayout(subjectRowsPanel, BoxLayout.Y_AXIS));
        JScrollPane scrollPane = new JScrollPane(subjectRowsPanel);
        scrollPane.setPreferredSize(new Dimension(640, 340));
        scrollPane.setBorder(BorderFactory.createTitledBorder("Subjects"));
        add(scrollPane, BorderLayout.CENTER);

        addSubjectRow();

        JPanel bottomPanel = new JPanel(new BorderLayout());
        JButton addSubjectBtn = new JButton("+ Add Subject");
        addSubjectBtn.addActionListener(e -> addSubjectRow());
        bottomPanel.add(addSubjectBtn, BorderLayout.WEST);

        JPanel actionPanel = new JPanel();
        JButton saveBtn = new JButton("Save Class");
        saveBtn.addActionListener(e -> onSave());
        JButton cancelBtn = new JButton("Cancel");
        cancelBtn.addActionListener(e -> dispose());
        actionPanel.add(saveBtn);
        actionPanel.add(cancelBtn);
        bottomPanel.add(actionPanel, BorderLayout.EAST);

        add(bottomPanel, BorderLayout.SOUTH);
    }

    private void addSubjectRow() {
        SubjectRow rowPanel = new SubjectRow(existingSubjects);
        subjectRows.add(rowPanel);
        subjectRowsPanel.add(rowPanel);
        subjectRowsPanel.revalidate();
        subjectRowsPanel.repaint();
        pack();
    }

    // ---------------- SAVE ----------------

    private void onSave() {
        if (activeTerm == null) {
            showError("There is no active term. Mark a term active first.");
            return;
        }

        String className = classNameField.getText().trim();
        int studentCount;
        try {
            studentCount = Integer.parseInt(studentCountField.getText().trim());
            if (studentCount <= 0) throw new NumberFormatException();
        } catch (NumberFormatException ex) {
            showError("Total students must be a positive number.");
            return;
        }

        try {
            // 1. Resolve teacher names (with confirmation) before anything is saved
            Map<String, Teacher> resolved = new HashMap<>();
            List<SubjectSpec> specs = new ArrayList<>();
            for (SubjectRow row : subjectRows) {
                String err = row.validateRow();
                if (err != null) {
                    showError(err);
                    return;
                }
                SubjectSpec spec = row.toSpec();
                for (String name : row.getTeacherNames()) {
                    Teacher t = resolveTeacher(name, resolved);
                    if (t == null) return;   // cancelled
                    spec.team.add(t);
                }
                specs.add(spec);
            }

            // 2. Validate and save in one go (the service removes a half-created class on failure)
            creationService.create(className, studentCount, specs);

            saved = true;
            JOptionPane.showMessageDialog(this,
                    "Class '" + className + "' created in " + activeTerm.getTermName()
                            + ".\nSelect it and click Regenerate to build its timetable.",
                    "Success", JOptionPane.INFORMATION_MESSAGE);
            dispose();

        } catch (IllegalArgumentException ex) {
            showError(ex.getMessage());
        } catch (SQLException ex) {
            showError("Database error while saving: " + ex.getMessage());
        }
    }

    /**
     * Looks the typed name up among existing teachers, ignoring case, titles, spaces and dots, and also
     * offering names that differ by one letter (e.g. "Resmi V" for "Reshmi V"). Each candidate is shown with
     * its email and the person confirms whether it is the same teacher. If none is confirmed, a new, unsaved
     * Teacher is returned. The same name always resolves to the same object within one save.
     * Returns null if the user cancelled.
     */
    private Teacher resolveTeacher(String name, Map<String, Teacher> cache) throws SQLException {
        String key = name.trim().toLowerCase();
        if (cache.containsKey(key)) return cache.get(key);

        for (Teacher candidate : TeacherMatcher.candidates(name, teacherDAO.findAll())) {
            int choice = JOptionPane.showConfirmDialog(this,
                    "You typed: " + name.trim() + "\nFound in the database: " + candidate.getName() +
                            " (" + candidate.getEmail() + ")\nIs this the same person?",
                    "Confirm Teacher", JOptionPane.YES_NO_CANCEL_OPTION);
            if (choice == JOptionPane.CANCEL_OPTION || choice == JOptionPane.CLOSED_OPTION) return null;
            if (choice == JOptionPane.YES_OPTION) {
                cache.put(key, candidate);
                return candidate;
            }
        }

        Teacher fresh = new Teacher();
        fresh.setName(name.trim());
        cache.put(key, fresh);
        return fresh;
    }

    private void showError(String message) {
        JOptionPane.showMessageDialog(this, message, "Cannot save", JOptionPane.ERROR_MESSAGE);
    }

    // ---------------- SUBJECT ROW COMPONENT ----------------

    private static class SubjectRow extends JPanel {
        private final JComboBox<Object> subjectCombo;
        private final JPanel newSubjectPanel;
        private final JTextField newCodeField;
        private final JTextField newNameField;
        private final JComboBox<Subject.Type> newTypeCombo;
        private final JTextField newWeeklyHoursField;
        private final JTextField newSessionLengthField;
        private final JTextField teachersField;

        SubjectRow(List<Subject> existingSubjects) {
            setLayout(new GridBagLayout());
            setBorder(BorderFactory.createEtchedBorder());
            GridBagConstraints gc = new GridBagConstraints();
            gc.insets = new Insets(3, 3, 3, 3);
            gc.fill = GridBagConstraints.HORIZONTAL;

            subjectCombo = new JComboBox<>();
            for (Subject s : existingSubjects) subjectCombo.addItem(s);
            subjectCombo.addItem("-- New Subject --");
            subjectCombo.addActionListener(e -> toggleNewSubjectPanel());

            gc.gridx = 0; gc.gridy = 0; add(new JLabel("Subject:"), gc);
            gc.gridx = 1; gc.gridy = 0; add(subjectCombo, gc);

            newSubjectPanel = new JPanel(new GridBagLayout());
            GridBagConstraints ngc = new GridBagConstraints();
            ngc.insets = new Insets(2, 2, 2, 2);
            ngc.fill = GridBagConstraints.HORIZONTAL;

            newCodeField = new JTextField(8);
            newNameField = new JTextField(14);
            newTypeCombo = new JComboBox<>(Subject.Type.values());
            newWeeklyHoursField = new JTextField(4);
            newSessionLengthField = new JTextField(4);

            ngc.gridx = 0; ngc.gridy = 0; newSubjectPanel.add(new JLabel("Code:"), ngc);
            ngc.gridx = 1; ngc.gridy = 0; newSubjectPanel.add(newCodeField, ngc);
            ngc.gridx = 2; ngc.gridy = 0; newSubjectPanel.add(new JLabel("Name:"), ngc);
            ngc.gridx = 3; ngc.gridy = 0; newSubjectPanel.add(newNameField, ngc);
            ngc.gridx = 0; ngc.gridy = 1; newSubjectPanel.add(new JLabel("Type:"), ngc);
            ngc.gridx = 1; ngc.gridy = 1; newSubjectPanel.add(newTypeCombo, ngc);
            ngc.gridx = 2; ngc.gridy = 1; newSubjectPanel.add(new JLabel("Weekly Hrs:"), ngc);
            ngc.gridx = 3; ngc.gridy = 1; newSubjectPanel.add(newWeeklyHoursField, ngc);
            ngc.gridx = 0; ngc.gridy = 2; newSubjectPanel.add(new JLabel("Session Len (labs):"), ngc);
            ngc.gridx = 1; ngc.gridy = 2; newSubjectPanel.add(newSessionLengthField, ngc);

            newSubjectPanel.setVisible(false);
            gc.gridx = 0; gc.gridy = 1; gc.gridwidth = 2;
            add(newSubjectPanel, gc);
            gc.gridwidth = 1;

            teachersField = new JTextField(28);
            teachersField.setToolTipText("Theory: one name. Lab: one or more names separated by commas, lead teacher first.");
            gc.gridx = 0; gc.gridy = 2; add(new JLabel("Teachers:"), gc);
            gc.gridx = 1; gc.gridy = 2; add(teachersField, gc);

            gc.gridx = 0; gc.gridy = 3; gc.gridwidth = 2;
            add(new JLabel("Theory: one teacher.  Lab: names separated by commas, lead first."), gc);
            gc.gridwidth = 1;
        }

        private void toggleNewSubjectPanel() {
            boolean isNew = "-- New Subject --".equals(subjectCombo.getSelectedItem());
            newSubjectPanel.setVisible(isNew);
            revalidate();
            repaint();
            Window w = SwingUtilities.getWindowAncestor(this);
            if (w != null) w.pack();
        }

        boolean isExistingSubjectSelected() {
            return subjectCombo.getSelectedItem() instanceof Subject;
        }

        /** The teacher names typed in, trimmed, empties dropped, repeats (ignoring case) removed. */
        List<String> getTeacherNames() {
            List<String> names = new ArrayList<>();
            for (String part : teachersField.getText().split(",")) {
                String n = part.trim();
                if (n.isEmpty()) continue;
                boolean dup = false;
                for (String existing : names) {
                    if (existing.equalsIgnoreCase(n)) dup = true;
                }
                if (!dup) names.add(n);
            }
            return names;
        }

        private static int parseInt(String text, int fallback) {
            try {
                return Integer.parseInt(text.trim());
            } catch (NumberFormatException e) {
                return fallback;
            }
        }

        SubjectSpec toSpec() {
            SubjectSpec spec = new SubjectSpec();
            if (isExistingSubjectSelected()) {
                spec.existingSubject = (Subject) subjectCombo.getSelectedItem();
            } else {
                spec.newCode = newCodeField.getText().trim();
                spec.newName = newNameField.getText().trim();
                spec.newType = (Subject.Type) newTypeCombo.getSelectedItem();
                spec.newWeeklyHours = parseInt(newWeeklyHoursField.getText(), 0);
                spec.newSessionLength = parseInt(newSessionLengthField.getText(), 0);
            }
            return spec;
        }

        /** Quick check of what the person typed; the service checks the rest. */
        String validateRow() {
            if (getTeacherNames().isEmpty()) {
                return "Every subject row needs at least one teacher name.";
            }
            if (!isExistingSubjectSelected()) {
                if (newCodeField.getText().trim().isEmpty() || newNameField.getText().trim().isEmpty()) {
                    return "New subject rows need both a code and a name.";
                }
                if (parseInt(newWeeklyHoursField.getText(), 0) <= 0) {
                    return "New subject '" + newCodeField.getText().trim() + "' needs a valid weekly hours value.";
                }
            }
            return null;
        }
    }
}