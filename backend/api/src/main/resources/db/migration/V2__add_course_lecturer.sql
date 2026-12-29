-- Lecturer who reviews a course's COURSEWORK requests (Course.lecturer).
-- Run this by hand before deploying with the prod profile: it validates the
-- schema and no migration tool is configured. The dev profile adds the column itself.
ALTER TABLE courses
    ADD COLUMN IF NOT EXISTS lecturerid UUID REFERENCES users (userid);
