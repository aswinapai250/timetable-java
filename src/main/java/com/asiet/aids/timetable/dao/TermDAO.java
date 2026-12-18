package com.asiet.aids.timetable.dao;

import com.asiet.aids.timetable.model.Term;
import com.asiet.aids.timetable.util.DBConnection;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * Handles the `term` table. Exactly one row has is_active = 1.
 */
public class TermDAO {

    /** All terms, newest first. */
    public List<Term> findAll() throws SQLException {
        String sql = "SELECT term_id, term_name, is_active FROM term ORDER BY term_id DESC";
        List<Term> terms = new ArrayList<>();

        try (Connection conn = DBConnection.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql);
             ResultSet rs = stmt.executeQuery()) {

            while (rs.next()) {
                terms.add(mapRow(rs));
            }
        }
        return terms;
    }

    /** The active term, or null if none is marked active. */
    public Term findActive() throws SQLException {
        String sql = "SELECT term_id, term_name, is_active FROM term WHERE is_active = 1 LIMIT 1";

        try (Connection conn = DBConnection.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql);
             ResultSet rs = stmt.executeQuery()) {

            if (rs.next()) {
                return mapRow(rs);
            }
        }
        return null;
    }

    /** Creates a new, inactive term and returns it. */
    public Term create(String termName) throws SQLException {
        String sql = "INSERT INTO term (term_name, is_active) VALUES (?, 0)";

        try (Connection conn = DBConnection.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {

            stmt.setString(1, termName);
            stmt.executeUpdate();

            try (ResultSet keys = stmt.getGeneratedKeys()) {
                if (keys.next()) {
                    return new Term(keys.getInt(1), termName, false);
                }
            }
        }
        return null;
    }

    /** Makes exactly one term active; the switch happens in one transaction. */
    public void setActive(int termId) throws SQLException {
        try (Connection conn = DBConnection.getConnection()) {
            boolean oldAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try (PreparedStatement clear = conn.prepareStatement("UPDATE term SET is_active = 0");
                 PreparedStatement set = conn.prepareStatement("UPDATE term SET is_active = 1 WHERE term_id = ?")) {

                clear.executeUpdate();
                set.setInt(1, termId);
                if (set.executeUpdate() != 1) {
                    throw new SQLException("No term with id " + termId);
                }
                conn.commit();
            } catch (SQLException e) {
                conn.rollback();
                throw e;
            } finally {
                conn.setAutoCommit(oldAutoCommit);
            }
        }
    }

    private Term mapRow(ResultSet rs) throws SQLException {
        return new Term(rs.getInt("term_id"), rs.getString("term_name"), rs.getInt("is_active") == 1);
    }
}