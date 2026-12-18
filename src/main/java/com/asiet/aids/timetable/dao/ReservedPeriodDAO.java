package com.asiet.aids.timetable.dao;

import com.asiet.aids.timetable.util.DBConnection;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Handles the `reserved_period` table: periods of a class that are fixed by the college for something
 * other than the class's own subjects (Minor/Honor/Remedial, an elective block, placement training...).
 * A reserved period has a label but no teacher and no room. The engine never puts a subject into it
 * and the class grid shows the label instead of "Free".
 */
public class ReservedPeriodDAO {

    /** slot_id -> label for one class. */
    public Map<Integer, String> findByClassId(int classId) throws SQLException {
        String sql = "SELECT slot_id, label FROM reserved_period WHERE class_id = ?";
        Map<Integer, String> result = new LinkedHashMap<>();

        try (Connection conn = DBConnection.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {

            stmt.setInt(1, classId);

            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    result.put(rs.getInt("slot_id"), rs.getString("label"));
                }
            }
        }
        return result;
    }

    /** Replaces ALL reserved periods of the given class with the given slot_id -> label map (one transaction). */
    public void replaceForClass(int classId, Map<Integer, String> slotToLabel) throws SQLException {
        try (Connection conn = DBConnection.getConnection()) {
            boolean oldAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try (PreparedStatement delete = conn.prepareStatement("DELETE FROM reserved_period WHERE class_id = ?");
                 PreparedStatement insert = conn.prepareStatement(
                         "INSERT INTO reserved_period (class_id, slot_id, label) VALUES (?, ?, ?)")) {

                delete.setInt(1, classId);
                delete.executeUpdate();

                for (Map.Entry<Integer, String> e : slotToLabel.entrySet()) {
                    insert.setInt(1, classId);
                    insert.setInt(2, e.getKey());
                    insert.setString(3, e.getValue());
                    insert.executeUpdate();
                }
                conn.commit();
            } catch (SQLException ex) {
                conn.rollback();
                throw ex;
            } finally {
                conn.setAutoCommit(oldAutoCommit);
            }
        }
    }

    public void deleteByClassId(int classId) throws SQLException {
        String sql = "DELETE FROM reserved_period WHERE class_id = ?";

        try (Connection conn = DBConnection.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {

            stmt.setInt(1, classId);
            stmt.executeUpdate();
        }
    }
}