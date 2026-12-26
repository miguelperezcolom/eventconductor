-- V69 and V70 created these two without a character set of their own, so they took the database's: text outside it was
-- refused, and a case-insensitive default made keys compare that way. Every other table is utf8mb4 with the binary
-- collation, and so are these now. PostgreSQL and Oracle compare exactly already.
ALTER TABLE buffered_message CONVERT TO CHARACTER SET utf8mb4 COLLATE utf8mb4_bin;
ALTER TABLE cron_state CONVERT TO CHARACTER SET utf8mb4 COLLATE utf8mb4_bin;
