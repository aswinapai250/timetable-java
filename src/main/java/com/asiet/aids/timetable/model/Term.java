package com.asiet.aids.timetable.model;

/**
 * One academic term, e.g. "2026-27 Odd". Exactly one term is active at a time.
 * Classes belong to a term; finished terms stay in the database and can be viewed
 * but never take part in scheduling the active term.
 */
public class Term {
    private int termId;
    private String termName;
    private boolean active;

    public Term() {
    }

    public Term(int termId, String termName, boolean active) {
        this.termId = termId;
        this.termName = termName;
        this.active = active;
    }

    public int getTermId() {
        return termId;
    }

    public void setTermId(int termId) {
        this.termId = termId;
    }

    public String getTermName() {
        return termName;
    }

    public void setTermName(String termName) {
        this.termName = termName;
    }

    public boolean isActive() {
        return active;
    }

    public void setActive(boolean active) {
        this.active = active;
    }

    @Override
    public String toString() {
        return termName + (active ? " (active)" : " (view only)");
    }
}