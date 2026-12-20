-- T604: which prompt injection signals the guard raised on this step's result (ADR-0020), comma-separated.
-- NULL when none, and for rows written before this column existed. Not part of the run summary: the guard's
-- envelope is already inside result_sha256.
ALTER TABLE ra_tool_call ADD COLUMN injection_signals VARCHAR(255) NULL;
