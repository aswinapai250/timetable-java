package com.asiet.aids.timetable.dao;

import com.asiet.aids.timetable.model.ClassGroup;
import com.asiet.aids.timetable.model.Room;
import com.asiet.aids.timetable.util.DBConnection;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/**
 * Handles all JDBC operations for the `class` table.
 *
 * Note: `class` holds only home_room_id as a foreign key, but our
 * ClassGroup model object wants a full Room object, not just an id.
 * So mapRow() here calls RoomDAO.findById() to build that nested object.
 * This means every read causes 2 queries (class + room) instead of 1 -
 * fine at our scale (8 classes), not something to optimize for this project.
 *
 * Every class belongs to a term (term_id). New classes go into the active term
 * unless a term id is set on the object. findByName() looks only in the active term.
 */
public class ClassGroupDAO {

    private static final String ACTIVE_TERM_SQL = "(SELECT term_id FROM term WHERE is_active = 1)";

    private final RoomDAO roomDAO = new RoomDAO();

    public void save(ClassGroup classGroup) throws SQLException {
        String sql = "INSERT INTO `class` (class_name, student_count, home_room_id, term_id) VALUES (?, ?, ?, ?)";

        try (Connection conn = DBConnection.getConnection()) {
            int termId = classGroup.getTermId();
            if (termId <= 0) {
                termId = activeTermId(conn);
            }

            try (PreparedStatement stmt = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
                stmt.setString(1, classGroup.getClassName());
                stmt.setInt(2, classGroup.getStudentCount());
                stmt.setInt(3, classGroup.getHomeRoom().getRoomId());
                stmt.setInt(4, termId);

                stmt.executeUpdate();

                try (ResultSet keys = stmt.getGeneratedKeys()) {
                    if (keys.next()) {
                        classGroup.setClassId(keys.getInt(1));
                    }
                }
            }
            classGroup.setTermId(termId);
        }
    }

    private int activeTermId(Connection conn) throws SQLException {
        try (PreparedStatement stmt = conn.prepareStatement("SELECT term_id FROM term WHERE is_active = 1 LIMIT 1");
             ResultSet rs = stmt.executeQuery()) {
            if (rs.next()) {
                return rs.getInt(1);
            }
        }
        throw new SQLException("No active term is set. Create a term and mark it active first.");
    }

    /** Every class of every term. */
    public List<ClassGroup> findAll() throws SQLException {
        return queryList("SELECT * FROM `class` ORDER BY term_id, class_name", null);
    }

    /** Classes of one term. */
    public List<ClassGroup> findByTerm(int termId) throws SQLException {
        return queryList("SELECT * FROM `class` WHERE term_id = ? ORDER BY class_name", termId);
    }

    /** Classes of the active term. */
    public List<ClassGroup> findInActiveTerm() throws SQLException {
        return queryList("SELECT * FROM `class` WHERE term_id = " + ACTIVE_TERM_SQL + " ORDER BY class_name", null);
    }

    private List<ClassGroup> queryList(String sql, Integer termId) throws SQLException {
        List<ClassGroup> classes = new ArrayList<>();

        try (Connection conn = DBConnection.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {

            if (termId != null) {
                stmt.setInt(1, termId);
            }

            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    classes.add(mapRow(rs));
                }
            }
        }
        return classes;
    }

    public ClassGroup findById(int classId) throws SQLException {
        String sql = "SELECT * FROM `class` WHERE class_id = ?";

        try (Connection conn = DBConnection.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {

            stmt.setInt(1, classId);

            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    return mapRow(rs);
                }
            }
        }
        return null;
    }

    /** Looks only in the active term, so the same class name can be reused in a later year. */
    public ClassGroup findByName(String className) throws SQLException {
        String sql = "SELECT * FROM `class` WHERE class_name = ? AND term_id = " + ACTIVE_TERM_SQL;

        try (Connection conn = DBConnection.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {

            stmt.setString(1, className);

            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    return mapRow(rs);
                }
            }
        }
        return null;
    }

    public void update(ClassGroup classGroup) throws SQLException {
        String sql = "UPDATE `class` SET class_name = ?, student_count = ?, home_room_id = ? WHERE class_id = ?";

        try (Connection conn = DBConnection.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {

            stmt.setString(1, classGroup.getClassName());
            stmt.setInt(2, classGroup.getStudentCount());
            stmt.setInt(3, classGroup.getHomeRoom().getRoomId());
            stmt.setInt(4, classGroup.getClassId());

            stmt.executeUpdate();
        }
    }

    public void delete(int classId) throws SQLException {
        String sql = "DELETE FROM `class` WHERE class_id = ?";

        try (Connection conn = DBConnection.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {

            stmt.setInt(1, classId);
            stmt.executeUpdate();
        }
    }

    private ClassGroup mapRow(ResultSet rs) throws SQLException {
        ClassGroup classGroup = new ClassGroup();
        classGroup.setClassId(rs.getInt("class_id"));
        classGroup.setClassName(rs.getString("class_name"));
        classGroup.setStudentCount(rs.getInt("student_count"));
        classGroup.setTermId(rs.getInt("term_id"));

        int homeRoomId = rs.getInt("home_room_id");
        Room homeRoom = roomDAO.findById(homeRoomId);
        classGroup.setHomeRoom(homeRoom);

        return classGroup;
    }
}