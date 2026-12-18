package com.asiet.aids.timetable.ui;

import com.asiet.aids.timetable.dao.ClassGroupDAO;
import com.asiet.aids.timetable.dao.ReservedPeriodDAO;
import com.asiet.aids.timetable.dao.SlotDAO;
import com.asiet.aids.timetable.dao.TeacherDAO;
import com.asiet.aids.timetable.dao.TermDAO;
import com.asiet.aids.timetable.dao.TimetableEntryDAO;
import com.asiet.aids.timetable.exception.SchedulingException;
import com.asiet.aids.timetable.model.ClassGroup;
import com.asiet.aids.timetable.model.Slot;
import com.asiet.aids.timetable.model.Teacher;
import com.asiet.aids.timetable.model.Term;
import com.asiet.aids.timetable.model.TimetableEntry;
import com.asiet.aids.timetable.service.ExcelImportService;
import com.asiet.aids.timetable.service.TimetableGenerationService;

import javax.swing.*;
import javax.swing.table.DefaultTableModel;
import java.awt.*;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

public class AdminTimetableViewer extends JFrame {

    private final ClassGroupDAO classGroupDAO = new ClassGroupDAO();
    private final TimetableEntryDAO entryDAO = new TimetableEntryDAO();
    private final TimetableGenerationService engine = new TimetableGenerationService();
    private final TeacherDAO teacherDAO = new TeacherDAO();
    private final TermDAO termDAO = new TermDAO();
    private final ReservedPeriodDAO reservedDAO = new ReservedPeriodDAO();
    private final SlotDAO slotDAO = new SlotDAO();

    private JComboBox<Term> termPicker;
    private JComboBox<String> modePicker;
    private JComboBox<ClassGroup> classPicker;
    private JComboBox<Teacher> teacherPicker;
    private JButton regenerateButton;
    private JButton addClassButton;
    private JButton importButton;
    private JButton reserveButton;

    private JTable table;
    private DefaultTableModel tableModel;
    private JTable legendTable;
    private DefaultTableModel legendModel;

    // true while the term list is being filled, so the picker does not reload classes half-way
    private boolean loadingTerms = false;

    private static final String[] COLUMNS = {
            "Period", "MON", "TUE", "WED", "THU", "FRI"
    };

    private static final String[] LEGEND_COLUMNS = {
            "Code", "Subject Name", "Teacher", "Room"
    };

    private static final String FREE_LABEL = "Free";

    public AdminTimetableViewer() {
        super("Timetable Generator - Admin View");
        setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);
        setSize(1400, 700);
        setLocationRelativeTo(null);

        buildUI();
        loadTerms();
        loadClasses();
    }

    private void buildUI() {
        JPanel topPanel = new JPanel(new FlowLayout(FlowLayout.LEFT));

        termPicker = new JComboBox<>();
        termPicker.addActionListener(e -> {
            if (!loadingTerms) loadClasses();
        });

        modePicker = new JComboBox<>(new String[]{"Class", "Teacher"});
        modePicker.addActionListener(e -> onModeChanged());

        classPicker = new JComboBox<>();
        classPicker.addActionListener(e -> loadCurrentView());

        teacherPicker = new JComboBox<>();
        teacherPicker.setVisible(false);
        teacherPicker.setRenderer(new DefaultListCellRenderer() {
            @Override
            public Component getListCellRendererComponent(JList<?> list, Object value,
                    int index, boolean isSelected, boolean cellHasFocus) {
                super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus);
                if (value instanceof Teacher) setText(((Teacher) value).getName());
                return this;
            }
        });
        teacherPicker.addActionListener(e -> loadCurrentView());

        regenerateButton = new JButton("Regenerate");
        regenerateButton.addActionListener(e -> onRegenerateClicked());

        JButton refreshButton = new JButton("Refresh");
        refreshButton.addActionListener(e -> loadCurrentView());

        addClassButton = new JButton("Add Class");
        addClassButton.addActionListener(e -> onAddClassClicked());

        importButton = new JButton("Import Excel");
        importButton.addActionListener(e -> onImportExcelClicked());

        reserveButton = new JButton("Reserved Periods");
        reserveButton.addActionListener(e -> onReservePeriodsClicked());

        topPanel.add(new JLabel("Term:"));
        topPanel.add(termPicker);
        topPanel.add(new JLabel("View:"));
        topPanel.add(modePicker);
        topPanel.add(classPicker);
        topPanel.add(teacherPicker);
        topPanel.add(regenerateButton);
        topPanel.add(refreshButton);
        topPanel.add(addClassButton);
        topPanel.add(importButton);
        topPanel.add(reserveButton);

        tableModel = new DefaultTableModel(COLUMNS, 0) {
            @Override
            public boolean isCellEditable(int row, int column) {
                return false;
            }
        };
        table = new JTable(tableModel);
        table.setRowHeight(36);
        table.getColumnModel().getColumn(0).setPreferredWidth(50);
        for (int i = 1; i <= 5; i++) {
            table.getColumnModel().getColumn(i).setPreferredWidth(260);
        }

        legendModel = new DefaultTableModel(LEGEND_COLUMNS, 0) {
            @Override
            public boolean isCellEditable(int row, int column) {
                return false;
            }
        };
        legendTable = new JTable(legendModel);

        JSplitPane splitPane = new JSplitPane(JSplitPane.VERTICAL_SPLIT,
                new JScrollPane(table), new JScrollPane(legendTable));
        splitPane.setResizeWeight(0.6);

        setLayout(new BorderLayout());
        add(topPanel, BorderLayout.NORTH);
        add(splitPane, BorderLayout.CENTER);
    }

    // ---------------- TERMS ----------------

    private void loadTerms() {
        loadingTerms = true;
        try {
            termPicker.removeAllItems();
            Term active = null;
            for (Term t : termDAO.findAll()) {
                termPicker.addItem(t);
                if (t.isActive()) active = t;
            }
            if (active != null) termPicker.setSelectedItem(active);
        } catch (SQLException ex) {
            showError("Failed to load terms: " + ex.getMessage());
        } finally {
            loadingTerms = false;
        }
    }

    /** True when the selected term is the active one; archived terms are view-only. */
    private boolean viewingActiveTerm() {
        Term term = (Term) termPicker.getSelectedItem();
        return term == null || term.isActive();
    }

    private void loadClasses() {
        try {
            Term term = (Term) termPicker.getSelectedItem();
            List<ClassGroup> classes = (term == null)
                    ? classGroupDAO.findInActiveTerm()
                    : classGroupDAO.findByTerm(term.getTermId());

            classPicker.removeAllItems();
            for (ClassGroup c : classes) {
                classPicker.addItem(c);
            }

            boolean editable = viewingActiveTerm();
            boolean teacherMode = "Teacher".equals(modePicker.getSelectedItem());
            regenerateButton.setEnabled(editable && !teacherMode);
            addClassButton.setEnabled(editable && !teacherMode);
            importButton.setEnabled(editable && !teacherMode);
            reserveButton.setEnabled(editable && !teacherMode);

            if (classPicker.getItemCount() > 0) {
                loadTimetableForSelectedClass();
            } else {
                tableModel.setRowCount(0);
                legendModel.setRowCount(0);
            }
        } catch (SQLException ex) {
            showError("Failed to load classes: " + ex.getMessage());
        }
    }

    // ---------------- CLASS VIEW ----------------

    private void loadTimetableForSelectedClass() {
        if (!"Class".equals(modePicker.getSelectedItem())) return;
        legendModel.setColumnIdentifiers(LEGEND_COLUMNS);
        ClassGroup selected = (ClassGroup) classPicker.getSelectedItem();
        if (selected == null) return;
        try {
            List<TimetableEntry> entries = entryDAO.findByClassId(selected.getClassId());

            java.util.Map<String, List<TimetableEntry>> lookup = new java.util.HashMap<>();
            for (TimetableEntry entry : entries) {
                String key = entry.getSlot().getDay() + "-" + entry.getSlot().getPeriod();
                lookup.computeIfAbsent(key, k -> new ArrayList<>()).add(entry);
            }

            // reserved periods of this class: "DAY-period" -> label (shown instead of "Free")
            java.util.Map<Integer, String> reserved = reservedDAO.findByClassId(selected.getClassId());
            java.util.Map<String, String> reservedByCell = new java.util.HashMap<>();
            for (Slot sl : slotDAO.findAll()) {
                String label = reserved.get(sl.getSlotId());
                if (label != null) reservedByCell.put(sl.getDay() + "-" + sl.getPeriod(), label);
            }

            tableModel.setRowCount(0);
            Slot.Day[] days = Slot.Day.values();
            for (int period = 1; period <= 7; period++) {
                Object[] row = new Object[6];
                row[0] = period;
                for (int col = 0; col < days.length; col++) {
                    String key = days[col] + "-" + period;
                    row[col + 1] = describeForClass(lookup.get(key), reservedByCell.get(key));
                }
                tableModel.addRow(row);
            }

            legendModel.setRowCount(0);
            for (Object[] legendRow : buildClassLegend(entries)) {
                legendModel.addRow(legendRow);
            }
        } catch (SQLException ex) {
            showError("Failed to load timetable: " + ex.getMessage());
        }
    }

    // One cell of the class grid. Co-teachers of the same lab are stored as separate rows,
    // so rows are grouped by batch + subject and each group is shown once.
    static String describeForClass(List<TimetableEntry> slotEntries) {
        return describeForClass(slotEntries, null);
    }

    // An empty cell shows its reserved label if the period is reserved, otherwise "Free".
    static String describeForClass(List<TimetableEntry> slotEntries, String reservedLabel) {
        if (slotEntries == null || slotEntries.isEmpty()) {
            return (reservedLabel == null || reservedLabel.isEmpty()) ? FREE_LABEL : reservedLabel;
        }

        java.util.Map<String, TimetableEntry> groups = new java.util.LinkedHashMap<>();
        for (TimetableEntry e : slotEntries) {
            String key = (e.getBatch() == null ? "x" : String.valueOf(e.getBatch().getBatchId()))
                    + "-" + e.getSubject().getSubjectId();
            groups.putIfAbsent(key, e);
        }

        if (groups.size() == 1) {
            TimetableEntry only = groups.values().iterator().next();
            if (only.getBatch() == null) {
                return only.getSubject().getSubjectName() + " - " + only.getSubject().getSubjectCode();
            }
        }

        List<TimetableEntry> list = new ArrayList<>(groups.values());
        list.sort(java.util.Comparator.comparing(
                (TimetableEntry x) -> x.getBatch() == null ? "" : x.getBatch().toString()));

        // one line per batch, so a long cell wraps instead of being cut off
        List<String> parts = new ArrayList<>();
        for (TimetableEntry e : list) {
            StringBuilder sb = new StringBuilder();
            if (e.getBatch() != null) sb.append(e.getBatch()).append(": ");
            sb.append(e.getSubject().getSubjectCode());
            if (e.getSubject().isLab()) sb.append(" @ ").append(e.getRoom().getRoomName());
            parts.add(sb.toString());
        }
        return "<html>" + String.join("<br>", parts) + "</html>";
    }

    // One legend row per subject, listing every teacher and (for labs) every lab room used.
    static List<Object[]> buildClassLegend(List<TimetableEntry> entries) {
        java.util.Map<Integer, String[]> names = new java.util.LinkedHashMap<>();
        java.util.Map<Integer, java.util.Set<String>> teachers = new java.util.HashMap<>();
        java.util.Map<Integer, java.util.Set<String>> rooms = new java.util.HashMap<>();

        for (TimetableEntry e : entries) {
            int id = e.getSubject().getSubjectId();
            names.putIfAbsent(id, new String[]{e.getSubject().getSubjectCode(), e.getSubject().getSubjectName()});
            teachers.computeIfAbsent(id, k -> new java.util.LinkedHashSet<>()).add(e.getTeacher().getName());
            if (e.getSubject().isLab()) {
                rooms.computeIfAbsent(id, k -> new java.util.TreeSet<>()).add(e.getRoom().getRoomName());
            }
        }

        List<Object[]> result = new ArrayList<>();
        for (java.util.Map.Entry<Integer, String[]> en : names.entrySet()) {
            int id = en.getKey();
            result.add(new Object[]{
                    en.getValue()[0],
                    en.getValue()[1],
                    String.join(", ", teachers.get(id)),
                    rooms.containsKey(id) ? String.join(", ", rooms.get(id)) : ""
            });
        }
        return result;
    }

    // ---------------- BUTTON HANDLERS ----------------

    private void onRegenerateClicked() {
        ClassGroup selected = (ClassGroup) classPicker.getSelectedItem();
        if (selected == null) return;

        int confirm = JOptionPane.showConfirmDialog(this,
                "This wipes the existing timetable for " + selected.getClassName() +
                        " and regenerates it. Continue?",
                "Confirm Regenerate", JOptionPane.YES_NO_OPTION);
        if (confirm != JOptionPane.YES_OPTION) return;

        try {
            engine.generateForClass(selected);
            JOptionPane.showMessageDialog(this,
                    "Regeneration successful for " + selected.getClassName() + ".",
                    "Success", JOptionPane.INFORMATION_MESSAGE);
            loadTimetableForSelectedClass();
        } catch (SchedulingException ex) {
            showError("Scheduling failed: " + ex.getMessage() +
                    "\n\nNote: the previous timetable for " + selected.getClassName() +
                    " was already cleared. Click Refresh to see the current " +
                    "(empty) state, or fix the underlying data and try again.");
        } catch (SQLException ex) {
            showError("Database error during regeneration: " + ex.getMessage());
        }
    }

    private void onAddClassClicked() {
        AddClassDialog dialog = new AddClassDialog(this);
        dialog.setVisible(true);
        if (dialog.isSaved()) {
            loadClasses();
        }
    }

    private void onReservePeriodsClicked() {
        ClassGroup selected = (ClassGroup) classPicker.getSelectedItem();
        if (selected == null) return;
        try {
            ReservePeriodsDialog dialog = new ReservePeriodsDialog(this, selected);
            dialog.setVisible(true);
            if (dialog.isSaved()) loadTimetableForSelectedClass();
        } catch (SQLException ex) {
            showError("Could not open reserved periods: " + ex.getMessage());
        }
    }

    private void loadCurrentView() {
        if ("Teacher".equals(modePicker.getSelectedItem())) loadTimetableForSelectedTeacher();
        else loadTimetableForSelectedClass();
    }

    private void onModeChanged() {
        boolean teacherMode = "Teacher".equals(modePicker.getSelectedItem());
        boolean editable = viewingActiveTerm();
        classPicker.setVisible(!teacherMode);
        teacherPicker.setVisible(teacherMode);
        // the teacher view always shows the active term, so the term picker is off there
        termPicker.setEnabled(!teacherMode);
        regenerateButton.setEnabled(!teacherMode && editable);
        addClassButton.setEnabled(!teacherMode && editable);
        importButton.setEnabled(!teacherMode && editable);
        reserveButton.setEnabled(!teacherMode && editable);
        if (teacherMode && teacherPicker.getItemCount() == 0) {
            loadTeachers();
        } else {
            loadCurrentView();
        }
        revalidate();
        repaint();
    }

    // ---------------- TEACHER VIEW ----------------

    private void loadTeachers() {
        try {
            teacherPicker.removeAllItems();
            for (Teacher t : teacherDAO.findAll()) teacherPicker.addItem(t);
        } catch (SQLException ex) {
            showError("Failed to load teachers: " + ex.getMessage());
        }
    }

    private void loadTimetableForSelectedTeacher() {
        Teacher selected = (Teacher) teacherPicker.getSelectedItem();
        if (selected == null) return;

        try {
            List<TimetableEntry> entries = entryDAO.findByTeacherId(selected.getTeacherId());
            java.util.Map<String, List<TimetableEntry>> lookup = new java.util.HashMap<>();
            java.util.Map<String, Object[]> legendRows = new java.util.LinkedHashMap<>();

            for (TimetableEntry e : entries) {
                String key = e.getSlot().getDay() + "-" + e.getSlot().getPeriod();
                lookup.computeIfAbsent(key, k -> new ArrayList<>()).add(e);

                String legendKey = e.getSubject().getSubjectId() + "-" + e.getClassGroup().getClassId();
                legendRows.putIfAbsent(legendKey, new Object[]{
                        e.getSubject().getSubjectCode(),
                        e.getSubject().getSubjectName(),
                        e.getClassGroup().getClassName(),
                        e.getRoom().getRoomName()
                });
            }

            tableModel.setRowCount(0);
            Slot.Day[] days = Slot.Day.values();
            for (int period = 1; period <= 7; period++) {
                Object[] row = new Object[6];
                row[0] = period;
                for (int col = 0; col < days.length; col++) {
                    row[col + 1] = describeForTeacher(lookup.get(days[col] + "-" + period));
                }
                tableModel.addRow(row);
            }

            legendModel.setRowCount(0);
            legendModel.setColumnIdentifiers(new Object[]{"Code", "Subject Name", "Class", "Room"});
            for (Object[] r : legendRows.values()) legendModel.addRow(r);
        } catch (SQLException ex) {
            showError("Failed to load teacher timetable: " + ex.getMessage());
        }
    }

    private String describeForTeacher(List<TimetableEntry> list) {
        if (list == null || list.isEmpty()) return "Free";
        StringBuilder sb = new StringBuilder();
        for (TimetableEntry e : list) {
            if (sb.length() > 0) sb.append(" | ");
            sb.append(e.getSubject().getSubjectCode()).append(" - ")
              .append(e.getClassGroup().getClassName());
            if (e.getBatch() != null) sb.append(" (").append(e.getBatch()).append(")");
            sb.append(" @ ").append(e.getRoom().getRoomName());
        }
        return sb.toString();
    }

    // ---------------- IMPORT ----------------

    private void onImportExcelClicked() {
        JFileChooser chooser = new JFileChooser();
        chooser.setDialogTitle("Choose the import template (.xlsx)");
        chooser.setFileFilter(new javax.swing.filechooser.FileNameExtensionFilter(
                "Excel workbook (*.xlsx)", "xlsx"));
        if (chooser.showOpenDialog(this) != JFileChooser.APPROVE_OPTION) return;

        ExcelImportService importer = new ExcelImportService();
        try {
            ExcelImportService.Report report = importer.analyze(chooser.getSelectedFile());

            JTextArea area = new JTextArea(report.summary(), 20, 90);
            area.setEditable(false);
            area.setLineWrap(true);
            area.setWrapStyleWord(true);
            JScrollPane scroll = new JScrollPane(area);

            if (!report.hasWork()) {
                JOptionPane.showMessageDialog(this, scroll,
                        "Import preview - nothing to import", JOptionPane.INFORMATION_MESSAGE);
                return;
            }
            int choice = JOptionPane.showConfirmDialog(this, scroll,
                    "Import preview - import the classes under WILL IMPORT?",
                    JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE);
            if (choice != JOptionPane.OK_OPTION) return;

            importer.execute(report);
            JOptionPane.showMessageDialog(this, "Imported: " + report.importedNames(),
                    "Import complete", JOptionPane.INFORMATION_MESSAGE);
            loadClasses();
        } catch (Exception ex) {
            showError("Import failed: " + ex.getMessage());
        }
    }

    private void showError(String message) {
        JOptionPane.showMessageDialog(this, message, "Error", JOptionPane.ERROR_MESSAGE);
    }

    public static void main(String[] args) {
        SwingUtilities.invokeLater(() -> new AdminTimetableViewer().setVisible(true));
    }
}