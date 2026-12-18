package com.asiet.aids.timetable.ui;

import com.asiet.aids.timetable.dao.ReservedPeriodDAO;
import com.asiet.aids.timetable.dao.SlotDAO;
import com.asiet.aids.timetable.model.ClassGroup;
import com.asiet.aids.timetable.model.Slot;

import javax.swing.*;
import javax.swing.table.DefaultTableModel;
import java.awt.*;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Lets the admin reserve periods of one class for things that are not its own subjects
 * (Minor/Honor/Remedial, an elective block, ...). Type a label into a cell to reserve that period;
 * leave it empty to keep the period for the class's subjects. The engine never puts a subject into a
 * reserved period, and the class grid shows the label instead of "Free".
 */
public class ReservePeriodsDialog extends JDialog {

    private final ClassGroup classGroup;
    private final ReservedPeriodDAO reservedDAO = new ReservedPeriodDAO();
    private final Slot[][] slotAt = new Slot[7][5];   // [period-1][day index]
    private final DefaultTableModel model;
    private final JTable table;
    private boolean saved = false;

    public ReservePeriodsDialog(Frame owner, ClassGroup classGroup) throws SQLException {
        super(owner, "Reserved periods - " + classGroup.getClassName(), true);
        this.classGroup = classGroup;

        List<Slot> slots = new SlotDAO().findAll();
        Slot.Day[] days = Slot.Day.values();
        for (Slot s : slots) {
            for (int d = 0; d < days.length; d++) {
                if (s.getDay() == days[d] && s.getPeriod() >= 1 && s.getPeriod() <= 7) {
                    slotAt[s.getPeriod() - 1][d] = s;
                }
            }
        }

        String[] columns = {"Period", "MON", "TUE", "WED", "THU", "FRI"};
        model = new DefaultTableModel(columns, 0) {
            @Override
            public boolean isCellEditable(int row, int column) {
                return column > 0;
            }
        };
        Map<Integer, String> existing = reservedDAO.findByClassId(classGroup.getClassId());
        for (int p = 0; p < 7; p++) {
            Object[] row = new Object[6];
            row[0] = p + 1;
            for (int d = 0; d < 5; d++) {
                Slot s = slotAt[p][d];
                row[d + 1] = (s != null && existing.containsKey(s.getSlotId())) ? existing.get(s.getSlotId()) : "";
            }
            model.addRow(row);
        }

        table = new JTable(model);
        table.setRowHeight(28);
        table.setCellSelectionEnabled(true);
        table.setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION);
        table.getColumnModel().getColumn(0).setPreferredWidth(60);

        JButton setLabelBtn = new JButton("Set label for selected cells...");
        setLabelBtn.addActionListener(e -> onSetLabel());
        JButton clearBtn = new JButton("Clear selected cells");
        clearBtn.addActionListener(e -> fillSelected(""));
        JButton saveBtn = new JButton("Save");
        saveBtn.addActionListener(e -> onSave());
        JButton cancelBtn = new JButton("Cancel");
        cancelBtn.addActionListener(e -> dispose());

        JPanel top = new JPanel(new FlowLayout(FlowLayout.LEFT));
        top.add(new JLabel("Select cells, then set a label. After saving, click Regenerate for this class."));

        JPanel bottom = new JPanel(new BorderLayout());
        JPanel left = new JPanel();
        left.add(setLabelBtn);
        left.add(clearBtn);
        JPanel right = new JPanel();
        right.add(saveBtn);
        right.add(cancelBtn);
        bottom.add(left, BorderLayout.WEST);
        bottom.add(right, BorderLayout.EAST);

        setLayout(new BorderLayout(6, 6));
        add(top, BorderLayout.NORTH);
        add(new JScrollPane(table), BorderLayout.CENTER);
        add(bottom, BorderLayout.SOUTH);
        setPreferredSize(new Dimension(820, 380));
        pack();
        setLocationRelativeTo(owner);
    }

    public boolean isSaved() {
        return saved;
    }

    private void onSetLabel() {
        String label = JOptionPane.showInputDialog(this,
                "Label for the selected periods (e.g. Minor/Honor/Remedial):", "Minor/Honor/Remedial");
        if (label == null) return;
        label = label.trim();
        if (label.isEmpty()) return;
        fillSelected(label);
    }

    private void fillSelected(String label) {
        int[] rows = table.getSelectedRows();
        int[] cols = table.getSelectedColumns();
        for (int r : rows) {
            for (int c : cols) {
                if (c > 0) model.setValueAt(label, r, c);
            }
        }
    }

    private void onSave() {
        if (table.isEditing()) table.getCellEditor().stopCellEditing();

        Map<Integer, String> result = new LinkedHashMap<>();
        for (int p = 0; p < 7; p++) {
            for (int d = 0; d < 5; d++) {
                Object v = model.getValueAt(p, d + 1);
                String label = v == null ? "" : v.toString().trim();
                if (label.isEmpty()) continue;
                Slot s = slotAt[p][d];
                if (s == null) {
                    JOptionPane.showMessageDialog(this, "There is no slot for period " + (p + 1) + " on that day.",
                            "Cannot save", JOptionPane.ERROR_MESSAGE);
                    return;
                }
                result.put(s.getSlotId(), label.length() > 60 ? label.substring(0, 60) : label);
            }
        }
        try {
            reservedDAO.replaceForClass(classGroup.getClassId(), result);
            saved = true;
            JOptionPane.showMessageDialog(this, result.size() + " period(s) reserved for " + classGroup.getClassName()
                    + ".\nClick Regenerate for this class to rebuild its timetable around them.",
                    "Saved", JOptionPane.INFORMATION_MESSAGE);
            dispose();
        } catch (SQLException ex) {
            JOptionPane.showMessageDialog(this, "Database error: " + ex.getMessage(),
                    "Cannot save", JOptionPane.ERROR_MESSAGE);
        }
    }
}