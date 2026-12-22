"""Translate a pg_dump --schema-only of one EventConductor schema into a MariaDB or Oracle baseline migration.

usage: translate.py <pg-dump.sql> <mariadb|oracle> <version> <engine>
"""
import re
import sys

dump, vendor, version, engine = sys.argv[1:5]
text = open(dump).read()

tables = {}      # name -> list of (col, type, default, notnull)
order = []
pks = {}         # table -> [cols]
uniques = []     # (name, table, cols)
indexes = []     # (name, table, unique, cols-text)

for m in re.finditer(r"CREATE TABLE public\.(\w+) \((.*?)\n\);", text, re.S):
    name, body = m.group(1), m.group(2)
    cols = []
    for line in body.strip().split("\n"):
        line = line.strip().rstrip(",")
        cm = re.match(r'("?[\w]+"?) (.+)$', line)
        col, rest = cm.group(1).strip('"'), cm.group(2)
        notnull = rest.endswith("NOT NULL")
        if notnull:
            rest = rest[: -len("NOT NULL")].strip()
        default = None
        dm = re.search(r" DEFAULT (.+)$", rest)
        if dm:
            default = dm.group(1)
            rest = rest[: dm.start()].strip()
        cols.append((col, rest, default, notnull))
    tables[name] = cols
    order.append(name)

for m in re.finditer(r"ALTER TABLE ONLY public\.(\w+)\s+ADD CONSTRAINT (\w+) (PRIMARY KEY|UNIQUE) \(([^)]*)\);", text):
    t, cname, kind, cols = m.groups()
    cols = [c.strip().strip('"') for c in cols.split(",")]
    if kind == "PRIMARY KEY":
        pks[t] = cols
    else:
        uniques.append((cname, t, cols))

for m in re.finditer(r"CREATE (UNIQUE )?INDEX (\w+) ON public\.(\w+) USING btree \((.*)\);", text):
    uniq, name, t, cols = m.groups()
    if "WHERE" in cols:
        raise SystemExit(f"partial index not handled: {name}")
    indexes.append((name, t, bool(uniq), cols))

if re.search(r"FOREIGN KEY|CREATE SEQUENCE|CREATE FUNCTION|CREATE TRIGGER|CREATE VIEW", text):
    raise SystemExit("unhandled object in dump")

# Oracle: names it reserves (MODE, VALUES) or will not start an identifier with (_), quoted exactly as the code
# emits them: Hibernate quotes "values" (backticks in the mapping) and "_order" (not a legal bare name) and keeps
# their case; the JDBC store writes "MODE", which is what the bare name means to Oracle.
QUOTE_ORACLE = {"_order": '"_order"', "mode": '"MODE"', "values": '"values"'}


def coltype(t, indexed=True):
    vm = re.match(r"character varying\((\d+)\)$", t)
    if vm:
        n = int(vm.group(1))
        if vendor == "mariadb" and n > 1000 and not indexed:
            return "TEXT"   # a row holds at most 65535 bytes of VARCHAR; TEXT lives off the row
        return f"VARCHAR({n})" if vendor == "mariadb" else f"VARCHAR2({n} CHAR)"
    if t == "character varying":
        return "VARCHAR(255)" if vendor == "mariadb" else "VARCHAR2(255 CHAR)"
    nm = re.match(r"numeric\((\d+),(\d+)\)$", t)
    if nm:
        return f"DECIMAL({nm.group(1)},{nm.group(2)})" if vendor == "mariadb" else f"NUMBER({nm.group(1)},{nm.group(2)})"
    m = {
        "mariadb": {"text": "LONGTEXT", "integer": "INT", "bigint": "BIGINT", "smallint": "SMALLINT",
                    "boolean": "BOOLEAN", "double precision": "DOUBLE", "real": "FLOAT",
                    "timestamp without time zone": "DATETIME(6)", "timestamp(6) without time zone": "DATETIME(6)",
                    "date": "DATE", "bytea": "LONGBLOB"},
        "oracle": {"text": "CLOB", "integer": "NUMBER(10)", "bigint": "NUMBER(19)", "smallint": "NUMBER(5)",
                   "boolean": "NUMBER(1)", "double precision": "BINARY_DOUBLE", "real": "BINARY_FLOAT",
                   "timestamp without time zone": "TIMESTAMP(6)", "timestamp(6) without time zone": "TIMESTAMP(6)",
                   "date": "DATE", "bytea": "BLOB"},
    }[vendor]
    if t not in m:
        raise SystemExit(f"unmapped type {t}")
    return m[t]


def default(d):
    if d is None:
        return ""
    d = d.replace("::character varying", "").replace("::text", "")
    if d in ("false", "true"):
        d = "0" if d == "false" else "1"
    elif d == "now()":
        d = "CURRENT_TIMESTAMP(6)" if vendor == "mariadb" else "SYSTIMESTAMP"
    elif not re.match(r"^-?\d+(\.\d+)?$|^'.*'$", d):
        raise SystemExit(f"unmapped default {d}")
    return f" DEFAULT {d}"


def ident(c):
    if vendor == "mariadb":
        return f"`{c}`" if c in ("values", "timestamp", "mode", "key", "order") else c
    return QUOTE_ORACLE.get(c, c)


def index_cols(cols):
    out = []
    for part in cols.split(","):
        part = part.strip().replace(" NULLS LAST", "").replace(" NULLS FIRST", "")
        bits = part.split(" ")
        out.append(" ".join([ident(bits[0].strip('"'))] + bits[1:]))
    return ", ".join(out)


TYPES = {t: {c: ty for c, ty, _, _ in cols} for t, cols in tables.items()}


def key_bytes(t, cols):
    total = 0
    for c in cols:
        ty = TYPES[t][c.split(" ")[0].strip('"')]
        vm = re.match(r"character varying\((\d+)\)", ty)
        if vm:
            total += int(vm.group(1)) * 4
        elif ty == "text":
            raise SystemExit(f"indexed TEXT column {t}.{c}")
        else:
            total += 8
    return total


out = []
hist = re.compile(r"history")
header = (f"-- EventConductor {engine} schema for {'MariaDB' if vendor == 'mariadb' else 'Oracle'}: the baseline at V{version},\n"
          f"-- the same tables, columns and indexes the PostgreSQL migrations in db/migration/{engine} reach at V{version}.\n"
          f"-- Generated from that schema (scripts/db/translate-schema.py) and checked by the schema-parity tests;\n"
          f"-- every later migration is written for each database by hand.\n")
out.append(header)
if vendor == "oracle":
    out.append("-- Each statement is idempotent (ORA-00955 / ORA-01408 / ORA-02260 / ORA-02261 are ignored), so it adopts a\n"
               "-- schema built by ddl-auto and runs on Oracle 19c, which has no IF NOT EXISTS.\n")


def oracle_block(stmt):
    s = stmt.replace("'", "''")
    return ("BEGIN\n  EXECUTE IMMEDIATE '" + s + "';\nEXCEPTION WHEN OTHERS THEN\n"
            "  IF SQLCODE NOT IN (-955, -1408, -2260, -2261) THEN RAISE; END IF;\nEND;\n/\n")


INDEXED = {}
for t, cols in pks.items():
    INDEXED.setdefault(t, set()).update(cols)
for _, t, cols in uniques:
    INDEXED.setdefault(t, set()).update(cols)
for _, t, _, cols in indexes:
    INDEXED.setdefault(t, set()).update(c.strip().split(" ")[0].strip('"') for c in cols.split(","))

for t in order:
    if hist.search(t):
        continue
    lines = []
    for c, ty, d, nn in tables[t]:
        lines.append(f"    {ident(c)} {coltype(ty, c in INDEXED.get(t, set()))}{default(d)}{' NOT NULL' if nn else ''}")
    if t in pks:
        if vendor == "mariadb" and key_bytes(t, pks[t]) > 3072:
            raise SystemExit(f"PK too long for MariaDB: {t}")
        named = "" if vendor == "mariadb" else f"CONSTRAINT pk_{t} "   # MariaDB ignores a primary key's name
        lines.append(f"    {named}PRIMARY KEY ({', '.join(ident(c) for c in pks[t])})")
    for cname, ut, cols in uniques:
        if ut == t:
            if vendor == "mariadb" and key_bytes(t, cols) > 3072:
                raise SystemExit(f"unique too long for MariaDB: {cname}")
            lines.append(f"    CONSTRAINT {cname} UNIQUE ({', '.join(ident(c) for c in cols)})")
    if vendor == "mariadb":
        out.append(f"CREATE TABLE IF NOT EXISTS {t} (\n" + ",\n".join(lines) +
                   "\n) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;\n")
    else:
        out.append(oracle_block(f"CREATE TABLE {t} (\n" + ",\n".join(lines) + "\n)"))

for name, t, uniq, cols in indexes:
    if hist.search(t):
        continue
    if vendor == "mariadb":
        kb = key_bytes(t, [c.strip() for c in cols.split(",")])
        if kb > 3072:
            raise SystemExit(f"index too long for MariaDB: {name} {kb}")
        out.append(f"CREATE {'UNIQUE ' if uniq else ''}INDEX IF NOT EXISTS {name} ON {t} ({index_cols(cols)});\n")
    else:
        out.append(oracle_block(f"CREATE {'UNIQUE ' if uniq else ''}INDEX {name} ON {t} ({index_cols(cols)})"))

print("\n".join(out), end="")
