package com.asiet.aids.timetable.service;

import com.asiet.aids.timetable.model.Teacher;

import java.util.ArrayList;
import java.util.List;

/**
 * Finds teachers in the database that a typed name probably refers to, so the same person is never
 * saved twice under slightly different spellings ("Resmi V" / "Reshmi V", "Sabitha MG" / "Sabitha M G").
 *
 * Names are compared with titles (Dr., Ms., Mr., Mrs., Prof.), spaces, dots and case removed.
 * Candidates are returned exact-after-cleaning first, then names that differ by one letter.
 * Nothing is merged automatically: the caller asks the person to confirm each candidate.
 */
public final class TeacherMatcher {

    private TeacherMatcher() {
    }

    /** Lower-case letters and digits only, with a leading title removed. */
    static String normalize(String name) {
        if (name == null) return "";
        String n = name.trim().toLowerCase().replaceAll("^(dr|mr|ms|mrs|prof)\\b\\.?\\s*", "");
        return n.replaceAll("[^a-z0-9]", "");
    }

    public static List<Teacher> candidates(String typedName, List<Teacher> all) {
        String typed = normalize(typedName);
        List<Teacher> exact = new ArrayList<>();
        List<Teacher> near = new ArrayList<>();
        if (typed.isEmpty()) return exact;

        for (Teacher t : all) {
            String other = normalize(t.getName());
            if (other.isEmpty()) continue;
            if (other.equals(typed)) {
                exact.add(t);
            } else if (typed.length() >= 5 && other.length() >= 5 && withinOneEdit(typed, other)) {
                near.add(t);
            }
        }
        exact.addAll(near);
        return exact;
    }

    /** True if the two strings differ by at most one inserted, deleted or changed letter. */
    static boolean withinOneEdit(String a, String b) {
        int la = a.length(), lb = b.length();
        if (Math.abs(la - lb) > 1) return false;
        int i = 0, j = 0, edits = 0;
        while (i < la && j < lb) {
            if (a.charAt(i) == b.charAt(j)) {
                i++;
                j++;
                continue;
            }
            if (++edits > 1) return false;
            if (la > lb) i++;
            else if (lb > la) j++;
            else {
                i++;
                j++;
            }
        }
        edits += (la - i) + (lb - j);
        return edits <= 1;
    }
}