-- Empty build-time schema for the peer queries in src/database.rs.
-- Runtime SQLite databases and their data are not used during image builds.
CREATE TABLE peer (
    guid BLOB PRIMARY KEY NOT NULL,
    id VARCHAR(100) NOT NULL,
    uuid BLOB NOT NULL,
    pk BLOB NOT NULL,
    created_at DATETIME NOT NULL DEFAULT(current_timestamp),
    user BLOB,
    status TINYINT,
    note VARCHAR(300),
    info TEXT NOT NULL
) WITHOUT ROWID;
