ALTER TABLE labs ADD COLUMN planned_students integer CHECK (planned_students > 0);
