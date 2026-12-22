-- The engine's Oracle lock dialect needs DBMS_LOCK (Configuration > Database > Oracle): a DBA grants it once.
ALTER SESSION SET CONTAINER = FREEPDB1;
GRANT EXECUTE ON SYS.DBMS_LOCK TO workflow;
EXIT;
