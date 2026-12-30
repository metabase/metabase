import json
import logging
import re

import sqlglot

# sqlglot's parser warnings quote raw chunks of the SQL being parsed ("... contains unsupported
# syntax. Falling back to parsing as a 'Command'."); silence them so customer SQL never reaches
# stderr/server logs.
logging.getLogger("sqlglot").setLevel(logging.CRITICAL)
import sqlglot.optimizer as optimizer
from sqlglot import exp
from sqlglot.dialects.clickhouse import ClickHouse
from sqlglot.dialects.dialect import Dialect
from sqlglot.errors import ParseError, TokenError
from sqlglot.optimizer.normalize_identifiers import normalize_identifiers

# sqlglot (as of 28.6.0) renders every placeholder in ClickHouse's named-parameter
# syntax `{name: Type}`, so a positional JDBC placeholder `?` (a nameless Placeholder)
# round-trips to `{?: }`, which ClickHouse rejects with "Expected substitution name"
# (Code 62). Compiled queries we rewrite can carry prepared-statement params — e.g.
# workspace table remapping of an incremental transform's checkpoint filter — so keep
# positional placeholders as `?`; named query parameters still take the upstream path.
_clickhouse_placeholder_sql = ClickHouse.Generator.placeholder_sql


def _placeholder_sql_keep_positional(self, expression: exp.Placeholder) -> str:
    if not expression.this:
        return "?"
    return _clickhouse_placeholder_sql(self, expression)


ClickHouse.Generator.placeholder_sql = _placeholder_sql_keep_positional


def is_quoted_identifier(name: str, dialect: str = None) -> bool:
    if not isinstance(name, str):
        return False
    else:
        exp.to_identifier
        # Using dummy_sql instead of exp.to_identifier so dialect can be provided
        dummy_sql = "SELECT 1 AS " + name
        ast = sqlglot.parse_one(dummy_sql, dialect=dialect)
        return ast.expressions[0].args.get("alias").args.get("quoted")

def needs_quoting(name: str, dialect: str = None) -> bool:
    """Check if an identifier needs to be quoted due to special characters."""
    if not name:
        return False
    # Check for common problematic characters
    if '-' in name or ' ' in name:
        return True
    # Starts with a digit
    if name[0].isdigit():
        return True
    # provided rename has quotes
    if is_quoted_identifier(name, dialect=dialect):
        return True
    return False

def parse_identifier(name: str, dialect: str = None):
    """The identifier `name` read the way the dialect reads a column alias, `SELECT 1 AS <name>`. None when `name` is
    not one identifier: `x,y`, `x;y`, a keyword such as `select`, or a name that does not parse."""
    if not name:
        return None
    try:
        ast = sqlglot.parse_one("SELECT 1 AS " + name, dialect=dialect)
    except Exception:
        return None
    if not isinstance(ast, exp.Select) or len(ast.expressions) != 1 or not isinstance(ast.expressions[0], exp.Alias):
        return None
    ident = ast.expressions[0].args.get("alias")
    if isinstance(ident, exp.Identifier) and (ident.quoted or ident.this == name):
        return ident
    return None

def temp_table_prefix(node, arg="this"):
    """
    The T-SQL temp table prefix of the table name that `node` holds under `arg`: "this" for a table expression, "table"
    for a column. "##" for a global temp table, "#" for a local one, and "" for any other table. SQLGlot keeps the
    prefix as a flag on the identifier rather than in its name.
    """
    identifier = node.args.get(arg)
    if not isinstance(identifier, exp.Identifier):
        return ""
    if identifier.args.get("global_"):
        return "##"
    if identifier.args.get("temporary"):
        return "#"
    return ""

def table_parts(table):
    """
    Extract (catalog, schema, table) 3-tuple from a table expression.
    Returns None if the table doesn't have a valid name (e.g., UDTFs).

    SQLGlot naming:
    - table.catalog → SQL catalog (e.g., BigQuery project, Snowflake database)
    - table.db      → SQL schema (e.g., BigQuery dataset, Postgres schema)
    - table.name    → table name, to which the T-SQL temp table prefix is added (see `temp_table_prefix`)
    """
    name = table.name
    if not isinstance(name, str) or not name:
        # UDTFs and other function-based sources don't have traditional table names
        return None
    return (table.catalog or None, table.db or None, temp_table_prefix(table) + name)

def write_target(node):
    """Whether the table `node` is the table an INSERT, UPDATE, DELETE or MERGE writes."""
    parent = node.parent
    # An INSERT with a column list keeps its target inside a Schema node: `INSERT INTO t (a, b)`.
    if isinstance(parent, exp.Schema) and parent.this is node:
        node, parent = parent, parent.parent
    return isinstance(parent, (exp.Insert, exp.Update, exp.Delete, exp.Merge)) and parent.this is node


def resolved_name(node, dialect=None):
    """The name the table or CTE `node` declares or refers to, as `dialect` resolves an identifier: in Postgres an
    unquoted name is folded to lower case and a quoted one is kept as written, in Snowflake an unquoted name is folded
    to upper case, and in T-SQL case is ignored. Two nodes name the same thing iff their resolved names are equal."""
    identifier = node.args.get("alias").this if isinstance(node, exp.CTE) else node.this
    if not isinstance(identifier, exp.Identifier):
        identifier = exp.to_identifier(node.alias if isinstance(node, exp.CTE) else node.name)
    return Dialect.get_or_raise(dialect).normalize_identifier(identifier.copy()).name


def shadowing_cte_names(node, dialect=None):
    """The CTE names that shadow a table at `node`: those declared by a query `node` sits inside, each as
    `resolved_name` gives it.

    No CTE name shadows the table an INSERT, UPDATE, DELETE or MERGE writes, except in T-SQL and MySQL: Postgres and
    the rest write the real table of that name, T-SQL writes through the CTE to the table it reads, and MySQL refuses
    the write, since a CTE cannot be written."""
    if dialect not in ("tsql", "mysql") and write_target(node):
        return set()
    names = set()
    own = set()
    current = node
    while current is not None:
        # A CTE does not shadow the table its own body reads: `WITH orders AS (SELECT * FROM orders)` selects
        # from the real table. A recursive CTE is the exception -- reading its own name is what recursion is.
        if isinstance(current, exp.CTE) and current.alias:
            declaration = current.parent
            if not (isinstance(declaration, exp.With) and declaration.args.get("recursive")):
                own.add(resolved_name(current, dialect))
        # Found by type rather than by arg name, which sqlglot spells `with_` in some versions and `with` in
        # others.
        for value in current.args.values():
            if isinstance(value, exp.With):
                names.update(resolved_name(cte, dialect) for cte in value.expressions if cte.alias)
        current = current.parent
    return names - own


def statements(sql, dialect=None):
    """Every statement in `sql`, without the empty ones a stray semicolon leaves behind.

    A caller asking what a query reads, or rewriting what it reads, is asking about the whole string it was handed:
    reading only the first statement answers a question nobody asked, quietly.
    """
    return [ast for ast in sqlglot.parse(sql, read=dialect) if ast is not None]


def _nonempty_statements(stmts):
    """`stmts` from `sqlglot.parse` without the empty ones: a stray semicolon parses as `None`, and a comment after a
    semicolon as a bare `exp.Semicolon`."""
    return [s for s in stmts if s is not None and not isinstance(s, exp.Semicolon)]


def table_references(ast, dialect=None):
    """Every table the statement `ast` names, as sqlglot Table nodes.

    A CTE reference, a derived table, a VALUES clause, a table function and a name after a lock's `OF` are not
    tables and are left out; the table a statement writes -- an INSERT, UPDATE, DELETE or MERGE target -- is one, and
    is included, even when a CTE of the statement has its name (see `shadowing_cte_names`).
    """
    for table in ast.find_all(exp.Table):
        if table_parts(table) is None:
            continue
        # `FOR UPDATE OF o` names a table or an alias of the query's FROM.
        if isinstance(table.parent, exp.Lock):
            continue
        if not table.db and not table.catalog and resolved_name(table, dialect) in shadowing_cte_names(table, dialect):
            continue
        yield table


def referenced_tables(sql: str, dialect: str = "postgres") -> str:
    """
    Extract table references from a SQL query.

    Returns a JSON array of [catalog, schema, table] 3-tuples:
    [[null, null, "users"], [null, "public", "orders"], ["myproject", "dataset", "events"]]

    Excludes CTEs, subquery aliases, and UDTFs.

    :param sql: SQL query string
    :param dialect: SQL dialect (postgres, mysql, snowflake, bigquery, redshift, duckdb)

    Examples:
        referenced_tables("SELECT * FROM users")
        => '[[null, null, "users"]]'

        referenced_tables("SELECT * FROM public.users")
        => '[[null, "public", "users"]]'

        referenced_tables("SELECT * FROM myproject.analytics.events", "bigquery")
        => '[["myproject", "analytics", "events"]]'
    """
    tables = {table_parts(table)
              for ast in statements(sql, dialect)
              for table in table_references(ast, dialect)}
    # Sort for deterministic output (nulls sort first via empty string)
    return json.dumps(sorted(tables, key=lambda x: (x[0] or "", x[1] or "", x[2])))

def referenced_fields(sql: str, dialect: str = "postgres") -> str:
    """
    Extract field references from a SQL query, returning only fields from actual database tables.

    Returns a JSON array of [catalog, schema, table, field] 4-tuples:
    [[null, null, "users", "id"], [null, "public", "orders", "total"]]

    Includes:
    - Wildcards as [catalog, schema, table, "*"]
    - All specific column references

    Excludes:
    - Fields created in CTEs or subqueries
    - Aliases (returns actual table names, not their aliases)
    - Computed/derived columns

    :param sql: SQL query string
    :param dialect: SQL dialect (postgres, mysql, snowflake, bigquery, redshift, duckdb)

    Examples:
        referenced_fields("SELECT id FROM users", "postgres")
        => '[[null, null, "users", "id"]]'

        referenced_fields("SELECT * FROM public.users", "postgres")
        => '[[null, "public", "users", "*"]]'

        referenced_fields("SELECT * FROM myproject.analytics.events", "bigquery")
        => '[["myproject", "analytics", "events", "*"]]'
    """
    ast = sqlglot.parse_one(sql, read=dialect)
    root_scope = optimizer.build_scope(ast)

    fields = set()

    # Collect all CTE names to exclude them
    cte_names = set()
    for cte in ast.find_all(exp.CTE):
        if cte.alias:
            cte_names.add(cte.alias)

    # Track scopes with unqualified wildcards
    unqualified_wildcard_scopes = []

    # Traverse all scopes to find column references
    for scope in root_scope.traverse():
        # Build a mapping of table aliases to table_parts tuples (catalog, schema, table)
        # Only include actual tables, not CTEs or subqueries
        alias_to_table_parts = {}
        for alias, source in scope.sources.items():
            if isinstance(source, exp.Table):
                table_name = source.name
                # Skip if this is actually a CTE reference
                if table_name and table_name not in cte_names and alias not in cte_names:
                    parts = table_parts(source)
                    if parts is not None:
                        alias_to_table_parts[alias] = parts

        # Check for unqualified wildcards (SELECT * without table qualification)
        if isinstance(scope.expression, exp.Select):
            for expr in scope.expression.expressions:
                if isinstance(expr, exp.Star):
                    unqualified_wildcard_scopes.append((scope, alias_to_table_parts))
                    break

        # Find all column references in this scope
        for column in scope.expression.find_all(exp.Column):
            column_name = column.name
            table_ref = column.table

            # Handle qualified wildcards (e.g., "users.*")
            if column_name == "*":
                if table_ref:
                    parts = alias_to_table_parts.get(table_ref)
                    if parts is not None:
                        # 4-tuple: (catalog, schema, table, field)
                        fields.add(parts + ("*",))
                continue

            # Regular column references
            if table_ref:
                parts = alias_to_table_parts.get(table_ref)
                if parts is not None:
                    fields.add(parts + (column_name,))
            else:
                # Column without explicit table qualifier
                # If there's only one source table, use that
                if len(alias_to_table_parts) == 1:
                    parts = list(alias_to_table_parts.values())[0]
                    fields.add(parts + (column_name,))

    # For scopes with unqualified wildcards, add wildcard entries for all tables
    for scope, alias_to_table_parts in unqualified_wildcard_scopes:
        for parts in alias_to_table_parts.values():
            fields.add(parts + ("*",))

    # Sort for deterministic output: catalog, schema, table, field
    return json.dumps(sorted(fields, key=lambda x: (x[0] or "", x[1] or "", x[2], x[3])))

def simple_query(sql: str, dialect: str = None) -> str:
    """
    Check if SQL is a simple SELECT (no LIMIT, OFFSET, or CTEs).

    Used by Workspaces to determine if automatic checkpoints can be inserted.

    Returns a JSON object with:
    - If simple: {"is_simple": true}
    - If not simple: {"is_simple": false, "reason": "..."}

    :param sql: SQL query string to check
    :param dialect: SQL dialect (postgres, mysql, snowflake, bigquery, etc.)

    Examples:
        simple_query("SELECT * FROM users")
        => '{"is_simple": true}'

        simple_query("SELECT * FROM users LIMIT 10")
        => '{"is_simple": false, "reason": "Contains a LIMIT"}'

        simple_query("WITH cte AS (SELECT 1) SELECT * FROM cte")
        => '{"is_simple": false, "reason": "Contains a CTE"}'
    """
    try:
        ast = sqlglot.parse_one(sql, read=dialect)

        # Must be a SELECT or Query type (CTE queries parse as Select with 'with' arg)
        if not isinstance(ast, (exp.Select, exp.Query)):
            return json.dumps({"is_simple": False, "reason": "Not a simple SELECT"})

        # No CTEs (WITH clause) - SQLGlot uses "with_" (with underscore) as the arg name
        if ast.args.get("with_"):
            return json.dumps({"is_simple": False, "reason": "Contains a CTE"})

        # For non-Select Query types (Union, Intersect, etc.), reject
        if not isinstance(ast, exp.Select):
            return json.dumps({"is_simple": False, "reason": "Not a simple SELECT"})

        # No LIMIT
        if ast.args.get("limit"):
            return json.dumps({"is_simple": False, "reason": "Contains a LIMIT"})

        # No OFFSET
        if ast.args.get("offset"):
            return json.dumps({"is_simple": False, "reason": "Contains an OFFSET"})

        return json.dumps({"is_simple": True})
    except ParseError as e:
        return json.dumps({"is_simple": False, "reason": str(e)})
    except Exception as e:
        return json.dumps({"is_simple": False, "reason": f"Unexpected error: {str(e)}"})

def _last_identifier(name):
    """The last identifier of `name`, an identifier or a dotted name of any depth."""
    while isinstance(name, exp.Dot):
        name = name.expression
    return name

def _wrap_base_table(table):
    """Build a self-UNION subquery that scans `table` once but strips any IDENTITY property inherited from it (see
    `add_into_clause`). Its alias is `table`'s alias or, without one, the last identifier of its name (the table part
    of `[srv].[erp].[dbo].[orders]`), quoted as it was, so a reserved word such as `[order]` keeps its brackets."""
    alias = table.args.get("alias")
    alias = (alias.this if alias is not None and alias.this is not None else _last_identifier(table.this)).copy()
    bare_table = table.copy()
    bare_table.set("alias", None)
    self_union = exp.union(
        exp.select("*").from_(bare_table.copy()),
        exp.select("*").from_(bare_table.copy()).where("1 = 0"),
        distinct=False,
    )
    return self_union.subquery(alias=alias)

def _parse_one_nonempty(sql, dialect):
    """`sqlglot.parse_one` of `sql` with its empty statements dropped (stray semicolons, and the comments the parser
    attaches to a semicolon): the one statement, or a Block of the statements when several are left. Raises
    `ParseError` when none is left."""
    stmts = _nonempty_statements(sqlglot.parse(sql, read=dialect))
    if not stmts:
        raise ParseError(f"No expression was parsed from '{sql}'")
    return exp.Block(expressions=stmts) if len(stmts) > 1 else stmts[0]

def add_into_clause(sql: str, table_name: str, dialect: str = None) -> str:
    """
    Add an INTO clause to a SELECT statement for SQL Server SELECT INTO syntax, and rewrite every
    base-table reference into a self-UNION subquery so the new table doesn't inherit a source
    column's IDENTITY property. A set operation (UNION, INTERSECT, EXCEPT) takes the INTO in its
    first SELECT. Empty statements around the SELECT are skipped: stray semicolons (`;WITH ...`), and
    the comments the parser attaches to a semicolon, which are dropped, such as a comment after the
    final semicolon (`SELECT ...; -- done`) or before a leading semicolon. SQL with more than one
    non-empty statement is an error.

    Transforms: SELECT * FROM products
    Into:       SELECT * INTO "new_table" FROM (SELECT * FROM products UNION ALL SELECT * FROM products WHERE 1 = 0) AS products

    Used by SQL Server transforms which require SELECT INTO syntax instead of CREATE TABLE AS SELECT.
    A plain `SELECT ... INTO` copies a directly-projected source IDENTITY column onto the new table,
    which later breaks an incremental append (`INSERT INTO <target> SELECT ...`) with SQL Server error
    8101. Wrapping each base table in a self-UNION breaks that IDENTITY lineage -- the UNION's second
    branch is always empty and gets elided by SQL Server's contradiction detection, so each table is
    still scanned once -- without touching filters, ORDER BY, TOP, or query params. CTEs, derived
    tables, table-valued functions, and T-SQL `#`/`##` temp tables are left untouched.

    A table with no explicit alias is wrapped under an alias equal to its bare name, and any column
    in the same scope that referenced it via a schema/catalog-qualified name (e.g. `dbo.products.id`,
    legal only against a real table) has that now-invalid qualifier stripped, since a derived table can
    only be referenced by its single-part alias.

    :param sql: The SELECT SQL query string
    :param table_name: The target table name (already formatted/quoted)
    :param dialect: SQL dialect (e.g., "tsql" for SQL Server)
    :return: Modified SQL string with INTO clause and base tables wrapped

    Examples:
        add_into_clause("SELECT * FROM products", '"PRODUCTS_COPY"', "tsql")
        => 'SELECT * INTO [PRODUCTS_COPY] FROM (SELECT * FROM products UNION ALL SELECT * FROM products WHERE 1 = 0) AS products'
    """
    ast = _parse_one_nonempty(sql, dialect)

    # T-SQL takes the INTO of a set operation (UNION, INTERSECT, EXCEPT) in its first SELECT.
    into_select = ast
    while isinstance(into_select, exp.SetOperation):
        into_select = into_select.this
    if not isinstance(into_select, exp.Select):
        raise ValueError("SQL must be a SELECT statement, or a set operation whose first query is one")

    cte_names = {cte.alias for cte in ast.find_all(exp.CTE) if cte.alias}
    seen_ids = set()

    for scope in optimizer.build_scope(ast).traverse():
        scope_replacements = []
        for alias, source in scope.sources.items():
            if not isinstance(source, exp.Table):
                continue
            table_name_only = source.name
            if not table_name_only or table_name_only in cte_names or alias in cte_names:
                continue
            # A T-SQL `#`/`##` temp table has no IDENTITY lineage worth breaking, and its derived-table alias would lose
            # the prefix that qualified column references keep.
            if temp_table_prefix(source):
                continue
            if id(source) in seen_ids:
                continue
            seen_ids.add(id(source))
            scope_replacements.append((source, alias))

        for table, alias in scope_replacements:
            # Columns in this scope may reference the table via a schema/catalog-qualified name
            # (e.g. `dbo.products.id`), which only resolves against a real table. Once the table
            # becomes a derived table it's only reachable by its single-part alias, so strip the
            # now-invalid qualifiers.
            for column in scope.source_columns(alias):
                column.set("db", None)
                column.set("catalog", None)
            table.replace(_wrap_base_table(table))

    # Create the Into expression with the table identifier
    # The table_name is pre-formatted, so parse it to preserve quotes
    into = exp.Into(this=exp.to_table(table_name))

    into_select.set("into", into)

    # Generate SQL in the target dialect
    return ast.sql(dialect=dialect)


def add_insert_clause(sql: str, table_name: str, dialect: str = None) -> str:
    """
    Make an INSERT INTO statement that inserts the result of a SELECT statement into a table.

    If the SELECT has a WITH clause, the WITH clause goes before INSERT INTO, as SQL Server requires.

    :param sql: The SELECT SQL query string
    :param table_name: The target table name (already formatted/quoted)
    :param dialect: SQL dialect (e.g., "tsql" for SQL Server)
    :return: The INSERT INTO SQL string

    Examples:
        add_insert_clause("WITH c AS (SELECT 1 AS x) SELECT x FROM c", '"T"', "tsql")
        => 'WITH c AS (SELECT 1 AS x) INSERT INTO [T] SELECT x FROM c'
    """
    ast = sqlglot.parse_one(sql, read=dialect)

    if not isinstance(ast, exp.Query):
        raise ValueError("SQL must be a SELECT statement")

    return exp.insert(ast, exp.to_table(table_name)).sql(dialect=dialect)


class _JoinStepsUnsupported(Exception):
    """A query `join_steps` refuses, with the reason it gives."""

    def __init__(self, reason):
        super().__init__(reason)
        self.reason = reason


def _set_args(node):
    """The names of `node`'s arguments that hold a value."""
    return {k for k, v in node.args.items() if v}


def _effective_name(identifier, dialect):
    """The name `identifier` resolves to in `dialect`, which folds an unquoted name and may keep a quoted one."""
    # H2 has no sqlglot dialect, and it folds unquoted names up where sqlglot's default folds them down.
    if dialect is None:
        return identifier.name if identifier.quoted else identifier.name.upper()
    return normalize_identifiers(identifier.copy(), dialect=dialect).name


def _reads_cte(node, cte_names, dialect):
    """Whether the table `node` is an unqualified name of one of the CTEs `cte_names`."""
    return not node.db and not node.catalog and _effective_name(node.this, dialect) in cte_names


def _join_step_source(node, cte_names, dialect):
    """A FROM or JOIN source as its kind (`table`, `cte` or `derived`), its table parts or None, and its alias.

    Anything that is not a plain named table is `derived`.
    Raises `_JoinStepsUnsupported` for a nested join tree or a LATERAL or APPLY source.
    """
    # Step queries copy the node whole, so what it carries (a table hint, a PIVOT) stays in them.
    if isinstance(node, exp.Lateral):
        raise _JoinStepsUnsupported("unsupported-source")
    # A join tree nested in a source would run in that source's step.
    # In `JOIN b JOIN c ON ... ON ...`, the join to `c` hangs off `b`.
    # A bracketed `JOIN (b JOIN c ON ...) ON ...` is a Subquery around something that is neither a query nor VALUES.
    bracketed = isinstance(node, exp.Subquery) and not isinstance(node.this, (exp.Query, exp.Values))
    if node.args.get("joins") or bracketed:
        raise _JoinStepsUnsupported("nested-join")
    if isinstance(node, exp.Table) and isinstance(node.this, exp.Identifier):
        parts = table_parts(node)
        if parts is not None:
            if _reads_cte(node, cte_names, dialect):
                return {"source": "cte", "table": None, "alias": node.alias_or_name}
            return {"source": "table", "table": list(parts), "alias": node.alias_or_name}
    return {"source": "derived", "table": None, "alias": node.alias_or_name}


def _join_step_strategy(join):
    """The join's strategy: `inner`, `left`, `right`, `full` or `cross`."""
    side = (join.side or "").upper()
    kind = (join.kind or "").upper()
    method = (join.method or "").upper()
    # A comma join has no side, kind, method or condition.
    if kind == "CROSS" or not (side or kind or method or _set_args(join) & {"on", "using"}):
        return "cross"
    # A SEMI join keeps the left rows that found a match, so its one count is the matched rows, whatever its side.
    if kind == "SEMI":
        return "inner"
    return {"LEFT": "left", "RIGHT": "right", "FULL": "full"}.get(side, "inner")


def _unsupported_join(join):
    """Whether `join` is of a type whose step counts would be wrong: a POSITIONAL, ANTI, ANY or Snowflake ASOF join."""
    # DuckDB's POSITIONAL join pairs rows by position and pads the shorter side, so no condition tells its matches.
    # An ANTI join keeps the left rows that found no match, so its one count would be read as the matched rows.
    # ClickHouse's ANY join keeps one match per left row, but its INNER form keeps one row per key on both sides.
    # Snowflake's ASOF join keeps unmatched left rows like a LEFT join, and has no INNER form to count its matches.
    return (
        (join.method or "").upper() == "POSITIONAL"
        or (join.kind or "").upper() in ("ANTI", "ANY")
        # sqlglot reads `INNER ANY JOIN` with ANY as the side.
        or (join.side or "").upper() == "ANY"
        or bool(join.args.get("match_condition"))
    )


def _inner_variant(join):
    """A copy of the outer `join` made an INNER join."""
    inner = join.copy()
    inner.set("side", None)
    if (inner.kind or "").upper() == "OUTER":
        inner.set("kind", None)
    return inner


def _whole_query(stmt):
    """The statement `stmt` without brackets around the whole of it, its WITH clauses, and whether it has a LIMIT.

    The WITH clauses and the LIMIT are those on the brackets and on the statement.
    A trailing ORDER BY or LIMIT on the brackets is dropped with the rest of what is outside FROM and JOIN.
    Raises `_JoinStepsUnsupported` for brackets with any other clause of their own.
    """
    scopes = [stmt]
    while isinstance(stmt, exp.Subquery) and not stmt.alias:
        if _set_args(stmt) - {"this", "with_", "order", "limit", "offset"}:
            raise _JoinStepsUnsupported("not-a-select")
        stmt = stmt.this
        scopes.append(stmt)
    withs = [scope.args["with_"] for scope in scopes if scope.args.get("with_")]
    return stmt, withs, any(scope.args.get("limit") for scope in scopes)


def _count_star():
    """The select expression `COUNT(*) AS n`."""
    return exp.alias_(exp.Count(this=exp.Star()), "n")


def _select(expressions, from_, joins):
    """The query `SELECT <expressions> FROM <from_> <joins>`."""
    return exp.Select(expressions=expressions, from_=from_.copy(), joins=[j.copy() for j in joins])


def _count_select(from_, joins):
    """The query `SELECT COUNT(*) AS n FROM <from_> <joins>`."""
    return _select([_count_star()], from_, joins)


def _two_counts(first, second):
    """Both one-row counts in one row: `SELECT w.n, m.n FROM (<first>) AS w CROSS JOIN (<second>) AS m`."""
    # Each count is a derived table rather than a scalar subquery so the query has a FROM clause, which some databases
    # (Oracle before 23c) require.
    return exp.Select(
        expressions=[exp.column("n", table="w"), exp.column("n", table="m")],
        from_=exp.From(this=first.subquery("w")),
        joins=[exp.Join(this=second.subquery("m"), kind="CROSS")],
    )


def _statement_refusal(stmt):
    """Why the parsed statement `stmt` has no FROM and JOIN sources to describe, or None."""
    if isinstance(stmt, exp.SetOperation):
        return "set-operation"
    if not isinstance(stmt, exp.Select):
        return "not-a-select"
    from_ = stmt.args.get("from_")
    if from_ is None or from_.this is None:
        return "no-from"
    return None


def _with_refusal(withs, limited):
    """Why step queries cannot carry the WITH clauses `withs` of a query, or None."""
    # Merging the clauses of two scopes could make a name mean another CTE.
    # The steps leave out LIMIT, which may be all that stops a recursive CTE.
    if len(withs) > 1 or (limited and any(with_.args.get("recursive") for with_ in withs)):
        return "unsupported-with"
    return None


def _join_refusal(stmt, withs):
    """Why the SELECT `stmt`, whose sources can be described, cannot have the rows of its joins counted, or None.

    The step queries carry the WITH clauses `withs`.
    """
    # Hive's `LATERAL VIEW` hangs off the SELECT, not a join.
    if stmt.args.get("laterals"):
        return "unsupported-join"
    # ClickHouse's SETTINGS and T-SQL's OPTION can change what a join returns or whether it runs at all, and the step
    # queries would leave them out.
    if stmt.args.get("settings") or stmt.args.get("options"):
        return "unsupported-join"
    joins = stmt.args.get("joins") or []
    kept = [*withs, stmt.args["from_"], *joins]
    # A placeholder is a value the step queries would have to be handed again, and nothing passes them on. One in a
    # clause the steps leave out does not matter.
    if any(node.find(exp.Placeholder, exp.Parameter) for node in kept):
        return "parameters"
    # A sample in anything the steps keep would pick different rows in each step query.
    if any(node.find(exp.TableSample) for node in kept):
        return "unsupported-source"
    if any(_unsupported_join(join) for join in joins):
        return "unsupported-join"
    # The condition of a comma or CROSS join, if it has one, is in WHERE, which the steps leave out, so its step would
    # count the whole cross product.
    if stmt.args.get("where") and any(_join_step_strategy(join) == "cross" for join in joins):
        return "comma-join"
    return None


def _join_steps_result(stmt, result):
    """The JSON of `result`, with `unlisted_joins` set if it lists no steps though the statement `stmt` has a join."""
    if stmt is not None and not result.get("steps") and stmt.find(exp.Join):
        result = dict(result, unlisted_joins=True)
    return json.dumps(result)


def join_steps(sql: str, dialect: str = None) -> str:
    """
    The row-count queries of each join in `sql`, a SELECT, taken one join at a time.

    The FROM source and every join are described, each with the SQL of a query that counts its rows.
    For the FROM source that is the source alone; for a join, the FROM source joined with every join up to and
    including it.
    The WHERE clause and everything else outside FROM and JOIN are left out.
    The WITH clause is kept whole when a source or a join condition reads one of its CTEs, and left out otherwise.

    For a LEFT, RIGHT or FULL join, the step query returns two counts in one row: the rows of the chain as written,
    and those where that last join found a match.
    The second count comes from the same chain with that join made INNER.
    Every other step query returns one count.

    Returns a JSON object.
    On success it is `{"status": "ok", "from": <source>, "base_sql": <sql>, "steps": [<step>, ...]}`.
    A source is `{"source": "table" | "cte" | "derived", "table": [catalog, schema, table] or null, "alias": ...}`.
    A step is a source with a `strategy` (`inner`, `left`, `right`, `full` or `cross`) and its `sql`.
    Otherwise it is `{"status": "unsupported", "reason": ...}`, with one of these reasons: `unparseable`,
    `set-operation`, `not-a-select`, `no-from`, `comma-join`, `unsupported-join`, `unsupported-source`, `nested-join`,
    `parameters` and `unsupported-with`.
    A query refused after its sources are read still has its `from` and `steps`, without SQL.
    One such reason is `unsupported-with`, for a query that reads a CTE and has several WITH clauses of its own, or a
    recursive one under a LIMIT.
    A result that lists no steps has `"unlisted_joins": true` if there is a join anywhere in the statement, such as
    inside a CTE or a branch of a UNION.
    Of several statements, only the first is read.

    Examples:
        join_steps("SELECT * FROM a LEFT JOIN b ON a.id = b.a_id WHERE a.x > 1")
        => '{"status": "ok", "from": {"source": "table", "table": [null, null, "a"], "alias": "a"},
             "base_sql": "SELECT COUNT(*) AS n FROM a",
             "steps": [{"source": "table", "table": [null, null, "b"], "alias": "b", "strategy": "left",
                        "sql": "SELECT w.n, m.n FROM (SELECT COUNT(*) AS n FROM a LEFT JOIN b ON a.id = b.a_id) AS w
                                CROSS JOIN (SELECT COUNT(*) AS n FROM a JOIN b ON a.id = b.a_id) AS m"}]}'

        join_steps("SELECT 1 UNION SELECT 2")
        => '{"status": "unsupported", "reason": "set-operation"}'
    """
    stmt = None
    try:
        try:
            stmts = _nonempty_statements(sqlglot.parse(sql, read=dialect))
        except (ParseError, TokenError):
            raise _JoinStepsUnsupported("unparseable")
        if not stmts:
            raise _JoinStepsUnsupported("unparseable")
        stmt = stmts[0]
        query, withs, limited = _whole_query(stmt)
        cte_names = {_effective_name(cte.args["alias"].this, dialect) for with_ in withs for cte in with_.expressions}
        reason = _statement_refusal(query)
        if reason:
            raise _JoinStepsUnsupported(reason)
        from_ = query.args["from_"]
        joins = query.args.get("joins") or []
        from_source = _join_step_source(from_.this, cte_names, dialect)
        sources = [
            dict(_join_step_source(join.this, cte_names, dialect), strategy=_join_step_strategy(join)) for join in joins
        ]
        # A CTE nothing here reads is left out, so that what it holds is no reason to refuse the query.
        reads_cte = any(
            isinstance(table.this, exp.Identifier) and _reads_cte(table, cte_names, dialect)
            for node in [from_, *joins]
            for table in node.find_all(exp.Table)
        )
        if not reads_cte:
            withs = []
        reason = _with_refusal(withs, limited) or _join_refusal(query, withs)
        if reason:
            return _join_steps_result(
                stmt, {"status": "unsupported", "reason": reason, "from": from_source, "steps": sources}
            )

        def step_sql(select):
            # The outermost query carries the WITH clause, so both counts of an outer join read the same CTEs.
            if withs:
                select.set("with_", withs[0].copy())
            return select.sql(dialect=dialect)

        steps = []
        for n, (join, source) in enumerate(zip(joins, sources), start=1):
            strategy = source["strategy"]
            chain = joins[:n]
            if strategy not in ("left", "right", "full"):
                step = _count_select(from_, chain)
            else:
                step = _two_counts(
                    _count_select(from_, chain), _count_select(from_, chain[:-1] + [_inner_variant(join)])
                )
            steps.append(dict(source, sql=step_sql(step)))
        return _join_steps_result(
            stmt,
            {
                "status": "ok",
                "from": from_source,
                "base_sql": step_sql(_count_select(from_, [])),
                "steps": steps,
            },
        )
    except _JoinStepsUnsupported as e:
        return _join_steps_result(stmt, {"status": "unsupported", "reason": e.reason})


def fold_keys(mapping):
    """
    Case-insensitive view of a replacement map, for matching an identifier written in another case.

    An identifier names the same thing however it is cased (Metabase treats every database as case-agnostic, see
    `macaw-options`), so `FROM people` must match a key of `PEOPLE`. Keys that differ only in case have no single
    answer, so they are dropped rather than resolved arbitrarily: an exact match still finds them.
    """
    folded = {}
    ambiguous = set()
    for key, value in mapping.items():
        folded_key = tuple(part.lower() if isinstance(part, str) else part for part in key)
        if folded_key in folded and folded[folded_key] != value:
            ambiguous.add(folded_key)
        folded[folded_key] = value
    return {key: value for key, value in folded.items() if key not in ambiguous}


def fold_lookup(folded, key):
    """The value `key` maps to in a [[fold_keys]] map, ignoring the case of every part."""
    return folded.get(tuple(part.lower() if isinstance(part, str) else part for part in key))


def _table_map(replacements):
    """The `tables` of a replacements map as (db, schema, table) -> replacement. `db` is the catalog (BigQuery project,
    ClickHouse database, etc), None when the key doesn't name one."""
    return {(key.get("db"), key.get("schema"), key["table"]): new_name
            for key, new_name in replacements.get("tables") or []}


def _part_matches(key_part, ref_part, quoted):
    """Whether one part of a replacement key names the same thing as the reference's."""
    if key_part is None or ref_part is None:
        return key_part is None and ref_part is None
    # A quoted reference is case-significant to the engine — Postgres `"Orders"` is not `orders` — so that part
    # matches only as written. An unquoted one matches whatever its case.
    return key_part == ref_part if quoted else key_part.lower() == ref_part.lower()


def _stored_name(name, quoted, unquoted_case):
    """The name of the object that `name` refers to, in the case the database stores it. `unquoted_case` is how the
    database reads an unquoted name: "lower" for one that folds its ASCII letters to lower case, "exact" for one that
    takes it as written."""
    if name and unquoted_case == "lower" and not quoted:
        return re.sub("[A-Z]+", lambda letters: letters.group().lower(), name)
    return name


def _find_table_replacement(table_map, db, schema, table, quoted, unquoted_case=None):
    """The replacement in `table_map` for the reference `db.schema.table`, whose parts were `quoted` as given, or
    None. With an `unquoted_case`, only a key that is the stored name of the reference matches, see `_stored_name`."""
    if unquoted_case:
        db, schema, table = (_stored_name(part, was_quoted, unquoted_case)
                             for part, was_quoted in zip((db, schema, table), quoted))
    # Most specific key first: (db, schema, table), then (None, schema, table), then (None, None, table).
    # A key without a db matches a reference in any catalog; a key with one only matches that catalog.
    # Each shape is tried as written before it is tried part by part, so an exact key always wins, and keys that
    # differ only in the case of an unquoted part answer nothing rather than one of them arbitrarily.
    shapes = ((db, schema, table), (None, schema, table), (None, None, table))
    for key in shapes:
        replacement = table_map.get(key)
        if replacement:
            return replacement
    if unquoted_case:
        return None
    for key in shapes:
        matched = [table_map[map_key]
                   for map_key in table_map
                   if all(_part_matches(map_part, ref_part, was_quoted)
                          for map_part, ref_part, was_quoted in zip(map_key, key, quoted))]
        if matched:
            # Keys that differ only in the case of an unquoted part are ambiguous unless they all name the same
            # replacement, and an ambiguous reference is left alone rather than pointed at one of them.
            first = matched[0]
            return first if all(other == first for other in matched) else None
    return None


def _quoted_parts(node, table_arg):
    """Which parts of a table reference the query quoted, in replacement-key order."""
    def quoted(arg):
        value = node.args.get(arg)
        return isinstance(value, exp.Identifier) and value.quoted

    return (quoted("catalog"), quoted("db"), quoted(table_arg))


def _set_identifier(node, arg, name, dialect):
    # Sets `arg` of `node` to the identifier `name`, quoted if the identifier it replaces was, if `name` comes
    # quoted, or if `name` needs quoting. A name that is not one identifier is quoted whole, so it reads back as
    # that one name. Some nodes hold non-Identifier children (e.g. Anonymous), which count as unquoted.
    original = node.args.get(arg)
    original_quoted = isinstance(original, exp.Identifier) and original.quoted
    parsed = parse_identifier(name, dialect)
    was_quoted = parsed is not None and parsed.quoted
    raw_name = parsed.this if was_quoted else name
    quoted = original_quoted or parsed is None or was_quoted or needs_quoting(raw_name, dialect)
    node.set(arg, exp.Identifier(this=raw_name, quoted=quoted))


def _replace_table(node, replacement, catalog_arg, schema_arg, table_arg, dialect):
    # Applies a table replacement to the name parts `node` keeps under the given args: a Table node keeps them in
    # catalog/db/this, a Column node keeps its qualifier in catalog/db/table. A string replacement renames the
    # table. A {db?, schema?, table?} replacement sets each part it names, and a nil db or schema clears that
    # qualifier, so {:schema nil :table "x"} turns `public.orders` into `x` (matching Macaw).
    if isinstance(replacement, str):
        replacement = {"table": replacement}
    for key, arg in (("db", catalog_arg), ("schema", schema_arg), ("table", table_arg)):
        if replacement.get(key):
            _set_identifier(node, arg, replacement[key], dialect)
        elif key != "table" and key in replacement and replacement[key] is None:
            node.set(arg, None)


# The expressions whose tables a column inside them can name.
_SCOPES = (exp.Select, exp.Insert, exp.Update, exp.Delete, exp.Merge)


def _visible_scopes(node):
    """Each of `_SCOPES` around `node` whose tables a name at `node` can refer to, innermost first. A CTE, a derived
    table that is not lateral, the query of an INSERT and the source of a MERGE do not see the tables of the query they
    stand in."""
    hidden = False
    while node.parent is not None:
        child, node = node, node.parent
        if (
            isinstance(child, exp.CTE)
            or (
                isinstance(child, exp.Subquery)
                and isinstance(node, (exp.From, exp.Join))
                and node.this is child
                # not the parentheses of `FROM (a JOIN b ON a.id = b.id)`
                and isinstance(child.unnest(), exp.Query)
            )
            or (isinstance(node, exp.Insert) and node.expression is child)
            or (isinstance(node, exp.Merge) and node.args.get("using") is child)
        ):
            hidden = True
        if isinstance(node, _SCOPES):
            if not hidden:
                yield node
            hidden = False


def replace_names(sql: str, replacements_json: str, dialect: str = None) -> str:
    """
    Replace schema, table, and column names in a SQL query.

    SECURITY NOTE: Replacement values are injected into the SQL AST without sanitization.
    This is safe because the only caller (workspaces/execute.clj) passes system-generated
    values: isolation schema names (mb__isolation_<slug>_<id>) and table names from
    database metadata. User input never flows into replacement values.

    Args:
        sql: SQL query string
        replacements_json: JSON-encoded map with keys:
            - schemas: {old_schema: new_schema}
            - tables: list of [[{schema?, table}, new_name], ...]. A key without a schema matches the table in any
              schema, and a key with the schema "" only a reference written without one.
            - columns: list of [[{schema?, table?, column}, new_name], ...]
            - unquoted_case: "lower" or "exact", how the database reads an unquoted table name (see `_stored_name`).
              The keys of `tables` are then stored names, and match only the references that name them. Without it, an
              unquoted name matches a key in any case.
        dialect: SQL dialect string

    Returns:
        Modified SQL string with replacements applied.

    Examples:
        replace_names("SELECT * FROM people", '{"tables": [[{"table": "people"}, "users"]]}', "postgres")
        => 'SELECT * FROM users'

        replace_names("SELECT id FROM orders", '{"columns": [[{"table": "orders", "column": "id"}, "user_id"]]}')
        => 'SELECT user_id FROM orders'
    """
    replacements = json.loads(replacements_json)
    schemas = replacements.get("schemas") or {}
    table_map = _table_map(replacements)
    unquoted_case = replacements.get("unquoted_case")
    # Columns: (schema, table, column) -> new name. `table` is None for a key that matches any table.
    column_map = {(key.get("schema"), key.get("table"), key["column"]): new_name
                  for key, new_name in replacements.get("columns") or []}
    folded_schemas = fold_keys({(name,): new_name for name, new_name in schemas.items()})

    def rewrite(ast):
        """The statement `ast` with every replacement applied."""

        # What a column qualifier without a schema can name in each of `_SCOPES`, by the id of the scope and the folded
        # name: the replacement, or None, of each table or alias of that name.
        exposed = {}

        def folded_name(node, arg):
            """The name under `arg` of `node`, equal for two names that refer to the same thing."""
            name = node.text(arg)
            return _stored_name(name, _quoted_parts(node, arg)[-1], unquoted_case) if unquoted_case else name.lower()

        def expose(node, name, replacement):
            names = exposed.setdefault(id(node.find_ancestor(*_SCOPES)), {})
            names.setdefault(name, []).append(replacement)

        def exposed_replacement(node, name):
            """The replacement of the table that the folded `name`, written without a schema at `node`, refers to, or
            None. None too when the innermost query that has the name has it twice, with different replacements."""
            for scope in _visible_scopes(node):
                named = exposed.get(id(scope), {}).get(name)
                if named:
                    return named[0] if all(other == named[0] for other in named) else None
            return None

        def rename_unqualified(node, arg):
            """Make the name under `arg` of `node`, written without a schema, follow the table it refers to."""
            replacement = exposed_replacement(node, folded_name(node, arg))
            new_name = replacement.get("table") if isinstance(replacement, dict) else replacement
            if new_name:
                _set_identifier(node, arg, new_name, dialect)

        for table_alias in ast.find_all(exp.TableAlias):
            if table_alias.name and not isinstance(table_alias.parent, exp.CTE):
                expose(table_alias.parent, folded_name(table_alias, "this"), None)
            # BigQuery keeps the alias of `UNNEST(e.kpis) AS kpi` as its column.
            elif not table_alias.name and isinstance(table_alias.parent, exp.Unnest) and table_alias.columns:
                expose(table_alias.parent, folded_name(table_alias.columns[0], "this"), None)

        def rename_fn(node):
            if isinstance(node, exp.Table):
                # SQLGlot stores a 3-part name as catalog.db.this: catalog is the BigQuery project or ClickHouse database,
                # db the schema. The replacement is looked up by the original parts, before the schema is renamed.
                db, schema, table = node.catalog or None, node.db, node.name
                new_schema = schemas.get(schema) or fold_lookup(folded_schemas, (schema,)) if schema else None
                if new_schema:
                    _set_identifier(node, "db", new_schema, dialect)
                # SQLGlot keeps the prefix of a T-SQL temp table out of its name, and `#orders` is not `orders`.
                if temp_table_prefix(node):
                    return node
                # A CTE name shadows a real table of the same name, so an unqualified reference to one declared in an
                # enclosing query names the CTE and must be left alone — renaming it would point the query at the
                # replacement table and silently skip the CTE.
                replacement = None
                if db or schema or resolved_name(node, dialect) not in shadowing_cte_names(node, dialect):
                    replacement = _find_table_replacement(
                        table_map, db, schema, table, _quoted_parts(node, "this"), unquoted_case
                    )
                if not node.alias:
                    expose(node, folded_name(node, "this"), replacement)
                if replacement:
                    _replace_table(node, replacement, "catalog", "db", "this", dialect)

            elif isinstance(node, exp.Column):
                # SQLGlot uses "" (not None) for a missing qualifier part.
                column, table = node.name, node.table
                # A qualifier naming a replaced table (e.g. `public.orders.id`) follows the table. One without a schema
                # follows the table it names in its own query, and stays without one: BigQuery takes no dataset there.
                # It may name an alias, a nested column or a T-SQL temp table instead, which is left alone.
                if table and node.db:
                    replacement = _find_table_replacement(
                        table_map, node.catalog or None, node.db, table, _quoted_parts(node, "table"), unquoted_case
                    )
                    if replacement:
                        _replace_table(node, replacement, "catalog", "db", "table", dialect)
                elif table and not temp_table_prefix(node, "table"):
                    rename_unqualified(node, "table")
                # A column key matches a column qualified by the key's table, or an unqualified column with any table
                # (the common case: "SELECT id FROM orders" with key {:table "orders" :column "id"}).
                def column_matches(key_table, key_column):
                    return (key_column.lower() == column.lower()
                            and (not table or (key_table or "").lower() == table.lower()))

                new_column = next((new_name
                                   for (_, key_table, key_column), new_name in column_map.items()
                                   if column_matches(key_table, key_column)),
                                  None)
                if new_column:
                    _set_identifier(node, "this", new_column, dialect)

            return node

        # Mutated in place rather than through `ast.transform`, whose copy detaches a node from its parents while the
        # function runs — and a CTE only shadows a table for the query that declares it, which is a question about
        # ancestors.
        table_nodes = list(ast.find_all(exp.Table))
        # `FOR UPDATE OF o` names a table or an alias of the query's FROM, as a column qualifier does.
        lock_targets = [node for node in table_nodes if isinstance(node.parent, exp.Lock)]
        for table_node in table_nodes:
            if not isinstance(table_node.parent, exp.Lock):
                rename_fn(table_node)
        for lock_target in lock_targets:
            if not lock_target.db:
                rename_unqualified(lock_target, "this")
            else:
                replacement = _find_table_replacement(
                    table_map, lock_target.catalog or None, lock_target.db, lock_target.name,
                    _quoted_parts(lock_target, "this"), unquoted_case
                )
                if replacement:
                    _replace_table(lock_target, replacement, "catalog", "db", "this", dialect)
        for column_node in list(ast.find_all(exp.Column)):
            rename_fn(column_node)
        return ast.sql(dialect=dialect)

    rewritten = [rewrite(ast) for ast in statements(sql, dialect)]
    return "; ".join(rewritten) if rewritten else sql


class _NotLocated(Exception):
    """A name `swap_tables` cannot find exactly in the text it was given."""


def _original_offset(split_offset, inserts):
    """The offset in SQL of the character at `split_offset` of the same SQL after `_split_placeholder_casts` put a
    space at each offset of `inserts`, which are ascending."""
    return split_offset - sum(1 for k, at in enumerate(inserts) if at + k < split_offset)


def _located(identifier, sql, tokens_by_start, inserts):
    """`(start, end)` of the text of `identifier` in `sql`, `end` exclusive. Raises `_NotLocated` unless the parser
    recorded where it read `identifier` and `sql` holds one token there with the identifier's name."""
    meta = identifier.meta if isinstance(identifier, exp.Identifier) else {}
    if "start" not in meta or "end" not in meta:
        raise _NotLocated()
    start = _original_offset(meta["start"], inserts)
    end = _original_offset(meta["end"], inserts)
    token = tokens_by_start.get(start)
    if token is None or token.end != end or token.text != identifier.this:
        raise _NotLocated()
    return (start, end + 1)


_DOT_BETWEEN_NAME_PARTS = re.compile(r"\s*\.\s*")


def _located_parts(node, args, sql, tokens_by_start, inserts):
    """`(start, end)` of each name part that `node` holds under `args`, in the order of `args`. Raises `_NotLocated`
    unless each is located (see `_located`), they follow one another in `sql`, and only a dot and whitespace stand
    between two of them."""
    spans = [_located(node.args[arg], sql, tokens_by_start, inserts) for arg in args if node.args.get(arg) is not None]
    for (_, previous_end), (next_start, _) in zip(spans, spans[1:]):
        if next_start < previous_end or not _DOT_BETWEEN_NAME_PARTS.fullmatch(sql, previous_end, next_start):
            raise _NotLocated()
    return spans


def _only_parens(tokens, dialect):
    """`(open, close)`, the offsets of the two parentheses, for each `ONLY (name)` among `tokens`. Postgres reads it
    as `ONLY name`, and SQLGlot does not parse it. Empty outside Postgres and Redshift."""
    if dialect not in ("postgres", "redshift"):
        return []
    types = [token.token_type for token in tokens]
    only, opening, closing, dot = (
        sqlglot.TokenType.ONLY, sqlglot.TokenType.L_PAREN, sqlglot.TokenType.R_PAREN, sqlglot.TokenType.DOT
    )
    parens = []
    for i in range(len(tokens) - 1):
        if types[i] != only or types[i + 1] != opening:
            continue
        close = next((k for k in range(i + 2, len(tokens)) if types[k] == closing), None)
        if close is None:
            continue
        # The parts of a name, a dot between each two.
        inner = types[i + 2 : close]
        if len(inner) % 2 == 1 and all(
            part == dot if n % 2 else part not in (dot, opening) for n, part in enumerate(inner)
        ):
            parens.append((tokens[i + 1].start, tokens[close].start))
    return parens


def _blanked(sql, offsets):
    """`sql` with a space in place of the character at each of `offsets`."""
    if not offsets:
        return sql
    chars = list(sql)
    for offset in offsets:
        chars[offset] = " "
    return "".join(chars)


def _query_source(table):
    """Whether the Table node `table` stands where a query reads rows from: in FROM or a JOIN, where every dialect
    takes a table alias. The target of an INSERT, UPDATE, DELETE or MERGE does not."""
    parent = table.parent
    # ClickHouse's `FROM t FINAL` parses as a Final node around the table.
    if isinstance(parent, exp.Final):
        parent = parent.parent
    # The first table of a parenthesized join, `FROM (a JOIN b ON ...)`, parses as a Subquery around the table.
    return isinstance(parent, (exp.From, exp.Join, exp.Subquery))


def _partition_clause(table, dialect):
    """Whether what the parser holds as the alias of `table` is Oracle's `PARTITION (...)` or `SUBPARTITION (...)`
    clause, which SQLGlot reads as an alias with a column list. Oracle takes no column list after a table alias."""
    alias = table.args.get("alias")
    return (
        dialect == "oracle"
        and alias is not None
        and bool(alias.args.get("columns"))
        and alias.this is not None
        and not alias.this.quoted
        and alias.name.lower() in ("partition", "subpartition")
    )


def _swapped_name(node, table_arg, replacement, dialect):
    """The name that `node`, a table reference or a column whose qualifier names a table, takes under `replacement`,
    as SQL in `dialect`. `node` keeps the table's name under `table_arg`."""
    swapped = exp.Table(
        **{to: exp.Identifier(this=part.this, quoted=part.quoted)
           for arg, to in (("catalog", "catalog"), ("db", "db"), (table_arg, "this"))
           for part in [node.args.get(arg)]
           if isinstance(part, exp.Identifier)}
    )
    _replace_table(swapped, replacement, "catalog", "db", "this", dialect)
    return swapped.sql(dialect=dialect)


def _swap_refusal(reason, detail):
    return json.dumps({"reason": reason, "reason_detail": detail})


def _renamed_replacement(name, unaliased_replacements, other_names):
    """`(replacement, None)` for `name`, a renamed table name, folded, where it stands alone as a column qualifier or
    a lock target; or `(None, refusal)` when `name` is also one of `other_names`, or names tables with different
    replacements. `unaliased_replacements` holds the replacements, JSON-encoded, of the replaced references that have no
    alias, by table name folded."""
    if name in other_names:
        return None, _swap_refusal("unaliased-name-reused", name)
    candidates = unaliased_replacements[name]
    if len(candidates) > 1:
        return None, _swap_refusal("ambiguous-table-name", name)
    return json.loads(next(iter(candidates))), None


# The words Postgres takes as a table name after a schema's dot and not as a table alias: its reserved key words, and
# those it allows only as function or type names. SQLGlot's generator knows the reserved words of MySQL and Redshift,
# and has no list for Postgres.
_PG_RESERVED_WORDS = frozenset(
    {
        "all", "analyse", "analyze", "and", "any", "array", "as", "asc", "asymmetric", "authorization", "binary",
        "both", "case", "cast", "check", "collate", "collation", "column", "concurrently", "constraint", "create",
        "cross", "current_catalog", "current_date", "current_role", "current_schema", "current_time",
        "current_timestamp", "current_user", "default", "deferrable", "desc", "distinct", "do", "else", "end",
        "except", "false", "fetch", "for", "foreign", "freeze", "from", "full", "grant", "group", "having", "ilike",
        "in", "initially", "inner", "intersect", "into", "is", "isnull", "join", "lateral", "leading", "left", "like",
        "limit", "localtime", "localtimestamp", "natural", "not", "notnull", "null", "offset", "on", "only", "or",
        "order", "outer", "overlaps", "placing", "primary", "references", "returning", "right", "select",
        "session_user", "similar", "some", "symmetric", "system_user", "table", "tablesample", "then", "to",
        "trailing", "true", "union", "unique", "user", "using", "variadic", "verbose", "when", "where", "window",
        "with",
    }
)

# The words DuckDB takes as a table name after a schema's dot and not as a table alias, among those that SQLGlot's
# DuckDB generator leaves bare.
_DUCKDB_RESERVED_WORDS = frozenset(
    {
        "asc", "check", "desc", "describe", "end", "false", "group", "lambda", "null", "pivot", "pivot_longer",
        "pivot_wider", "show", "true", "unpivot",
    }
)

# Per dialect, the words that its generator leaves bare and that `_table_alias` quotes.
_RESERVED_WORDS = {"postgres": _PG_RESERVED_WORDS, "duckdb": _DUCKDB_RESERVED_WORDS}

# The dialects whose database folds an unquoted name to lower case.
_LOWER_FOLDING_DIALECTS = frozenset({"postgres", "redshift"})


def _table_alias(identifier, written, dialect):
    """The alias that names what the table name `identifier` names, written in the SQL as `written`: `written`, or,
    when `identifier` is an unquoted word that `dialect` reserves, the word quoted, in the case the database folds an
    unquoted name to."""
    if identifier.quoted:
        return written
    name = identifier.this
    folded = name.lower() if dialect in _LOWER_FOLDING_DIALECTS else name
    reserved = name.lower() in _RESERVED_WORDS.get(dialect, ())
    # The generator also quotes a word its own dialect reserves.
    alias = exp.Identifier(this=folded, quoted=reserved).sql(dialect=dialect)
    return written if alias == folded else alias


def swap_tables(sql: str, replacements_json: str, dialect: str = None) -> str:
    """
    `sql` with each table reference that `replace_names` would replace under the `tables` of `replacements_json`
    written as its replacement, and every other character as given.

    Returns JSON: `{"sql": ...}`, or `{"reason": ..., "reason_detail": ...}` when a reference cannot be replaced in
    the text. Nothing in `sql` is reconstructed from the parsed tree: the tree only says where each name is.

    `alias?` in `replacements_json`, true by default, says whether a replaced reference can be given an alias.

    What changes in the text:
      - The whole name of a replaced reference, `orders`, `public.orders` or `"s"."Orders"`, becomes the name
        `replace_names` would give it, written by the dialect's generator.
      - When `alias?` is true, a replaced reference in FROM or a JOIN that has no alias takes its own table name, as
        written, as its alias: `FROM public.orders` becomes `FROM mb_tmp AS orders`. Column qualifiers that name the
        table, `orders.id`, then resolve as they did, and are not changed.
      - When `alias?` is true, a column qualifier that names a replaced table with its schema, `public.orders.id`,
        loses the schema, since an alias has none. When `alias?` is false, the qualifier becomes the replacement's
        name instead.
      - An unquoted table name that the dialect reserves is quoted where it becomes an alias or loses its schema,
        in the case the database folds it to: on Postgres, `FROM public.Order` becomes `FROM mb_tmp AS "order"`, and
        `public.order.id` becomes `"order".id`.
      - A replaced reference that has no alias and is not in FROM or a JOIN, such as the table an INSERT, UPDATE
        or DELETE writes, becomes the replacement's name with no alias, since not every dialect takes one there.
        Its table name is then called renamed. In that statement, no other unaliased reference to a table of that
        name takes an alias, and each column qualifier that names it, `orders.id` or `public.orders.id`, becomes
        the replacement's name, unquoted even for a reserved word: `UPDATE orders SET n = 0 WHERE orders.id = 1`
        and `UPDATE public.order SET n = 0 WHERE public.order.id = 1` both become
        `UPDATE mb_tmp SET n = 0 WHERE mb_tmp.id = 1`. When `alias?` is false, a replaced reference in FROM or a
        JOIN that has no alias is treated the same way.
      - On Oracle, a replaced reference with a `PARTITION (...)` or `SUBPARTITION (...)` clause and no alias is
        also given no alias, and its table name is renamed.

    A name after a lock's `OF`, as in `FOR UPDATE OF orders`, stays as written: it names the table as FROM shows it.
    A renamed name there becomes the replacement's name, as a column qualifier does.

    Reasons:
      - "reference-not-located", detail the table, or None when two replaced spans overlap: the parser recorded no
        position for one of the reference's name parts, the text at that position is not that name, something other
        than a dot stands between two parts (a comment), or the reference is a T-SQL `#` temp table.
      - "ambiguous-table-name", detail the table name: a column qualifier without a schema has a renamed name that two
        replaced tables with different replacements have; or (when `alias?` is true) two references in FROM or a JOIN
        without an alias have the same table name and different replacements, so one alias cannot stand for both.
      - "unaliased-name-reused", detail the table name: a column qualifier without a schema, or a lock target, has
        a renamed name that the statement also gives to an alias, a CTE or a table that is not replaced.

    Raises ValueError when `replacements_json` holds `schemas` or `columns`.
    """
    replacements = json.loads(replacements_json)
    if replacements.get("schemas") or replacements.get("columns"):
        raise ValueError("swap_tables replaces tables only")
    table_map = _table_map(replacements)
    aliasing = replacements.get("alias?", True)
    inserts = _placeholder_cast_offsets(sql, dialect)
    tokens = list(sqlglot.tokenize(sql, read=dialect))
    tokens_by_start = {token.start: token for token in tokens}
    # The token after each token, by the offset after the earlier token's last character.
    following = {token.end + 1: after for token, after in zip(tokens, tokens[1:])}
    only_parens = _only_parens(tokens, dialect)
    only_closes = {close for _, close in only_parens}
    edits = []
    # The replacements of the references that take their table name as alias, by that name folded.
    alias_replacements = {}
    # The parse reads `ONLY name` where the text has `ONLY (name)`: no offset moves.
    parsed_sql = _blanked(sql, [offset for pair in only_parens for offset in pair])
    for ast in statements(_split_placeholder_casts(parsed_sql, dialect), dialect):
        replaced = []
        for table in table_references(ast, dialect):
            replacement = _find_table_replacement(
                table_map, table.catalog or None, table.db, table.name, _quoted_parts(table, "this")
            )
            if replacement:
                replaced.append((table, replacement))
        unaliased = [
            (table, replacement)
            for table, replacement in replaced
            if table.args.get("alias") is None or _partition_clause(table, dialect)
        ]
        unaliased_replacements = {}
        for table, replacement in unaliased:
            unaliased_replacements.setdefault(table.name.lower(), set()).add(json.dumps(replacement, sort_keys=True))
        # The table names, folded, of the references that are given no alias. An alias on another reference of
        # that name would take over the qualifiers that name this one.
        renamed = {
            table.name.lower()
            for table, _ in unaliased
            if not aliasing or not _query_source(table) or _partition_clause(table, dialect)
        }
        for table, replacement in replaced:
            label = ".".join(part for part in table_parts(table) if part)
            try:
                if temp_table_prefix(table):
                    raise _NotLocated()
                spans = _located_parts(table, ("catalog", "db", "this"), sql, tokens_by_start, inserts)
            except _NotLocated:
                return _swap_refusal("reference-not-located", label)
            text = _swapped_name(table, "this", replacement, dialect)
            name_start, name_end = spans[-1]
            end = name_end
            if table.args.get("alias") is None and table.name.lower() not in renamed:
                # An inheritance star, `orders*`, and the parenthesis that closes `ONLY (orders)` come before the
                # alias.
                suffix = following.get(name_end)
                if suffix is not None and (suffix.token_type == sqlglot.TokenType.STAR or suffix.start in only_closes):
                    end = suffix.end + 1
                # Oracle takes no AS before a table alias.
                text += sql[name_end:end] + (" " if dialect == "oracle" else " AS ") + _table_alias(
                    table.this, sql[name_start:name_end], dialect
                )
                alias_replacements.setdefault(table.name.lower(), set()).add(json.dumps(replacement, sort_keys=True))
            edits.append((spans[0][0], end, text))
        # What else a qualifier with a renamed name could name: an alias, a CTE, or a table that is not replaced.
        replaced_ids = {id(table) for table, _ in replaced}
        other_names = {alias.name.lower() for alias in ast.find_all(exp.TableAlias)} | {
            table.name.lower()
            for table in ast.find_all(exp.Table)
            if table.args.get("alias") is None
            and id(table) not in replaced_ids
            and not isinstance(table.parent, exp.Lock)
        }
        for column in ast.find_all(exp.Column):
            if not column.table:
                continue
            name = column.table.lower()
            if column.db:
                replacement = _find_table_replacement(
                    table_map, column.catalog or None, column.db, column.table, _quoted_parts(column, "table")
                )
                if not replacement:
                    continue
            elif name in renamed:
                replacement, refusal = _renamed_replacement(name, unaliased_replacements, other_names)
                if refusal:
                    return refusal
            else:
                # A qualifier without a schema names the table as the reference's alias does, and stays as written.
                continue
            try:
                spans = _located_parts(column, ("catalog", "db", "table"), sql, tokens_by_start, inserts)
            except _NotLocated:
                label = ".".join(part for part in (column.catalog, column.db, column.table) if part)
                return _swap_refusal("reference-not-located", label)
            name_start, name_end = spans[-1]
            if name in renamed or not aliasing:
                edits.append((spans[0][0], name_end, _swapped_name(column, "table", replacement, dialect)))
            else:
                # The reference took the table's name as its alias, and an alias has no schema.
                written = sql[name_start:name_end]
                alias = _table_alias(column.args["table"], written, dialect)
                if alias == written:
                    edits.append((spans[0][0], name_start, ""))
                else:
                    edits.append((spans[0][0], name_end, alias))
        # A lock target names a table as its query's FROM shows it. A renamed table has no alias there.
        for lock in ast.find_all(exp.Lock):
            for target in lock.expressions:
                if not isinstance(target, exp.Table) or target.db or target.name.lower() not in renamed:
                    continue
                replacement, refusal = _renamed_replacement(target.name.lower(), unaliased_replacements, other_names)
                if refusal:
                    return refusal
                try:
                    spans = _located_parts(target, ("this",), sql, tokens_by_start, inserts)
                except _NotLocated:
                    return _swap_refusal("reference-not-located", target.name)
                edits.append((spans[0][0], spans[-1][1], _swapped_name(target, "this", replacement, dialect)))
    for name, replaced_by in sorted(alias_replacements.items()):
        if len(replaced_by) > 1:
            return _swap_refusal("ambiguous-table-name", name)
    edits.sort()
    parts, last = [], 0
    for start, end, text in edits:
        if start < last:
            return _swap_refusal("reference-not-located", None)
        parts.extend((sql[last:start], text))
        last = end
    parts.append(sql[last:])
    return json.dumps({"sql": "".join(parts)})


#############################################################################
# Field References (Macaw-compatible output)
#############################################################################

def field_references(sql: str, dialect: str = "postgres") -> str:
    """
    Extract field references from SQL, returning used and returned fields.

    This is the SQLGlot equivalent of Macaw's field-references function.
    Returns a JSON object with:
    - used_fields: list of field specs from WHERE, JOIN ON, GROUP BY, ORDER BY
    - returned_fields: list of field specs from SELECT clause (ordered)
    - errors: list of validation errors

    Each field spec has:
    - type: single_column, all_columns, custom_field, composite_field, or unknown_columns
    - column: column name (for single_column)
    - alias: column alias (null if none)
    - source_columns: nested list of possible source columns
    - table: table info (for all_columns)
    - member_fields: list of fields (for composite_field)
    """
    try:
        ast = sqlglot.parse_one(sql, read=dialect)
    except ParseError:
        return json.dumps({
            "used_fields": [],
            "returned_fields": [],
            "errors": [{"type": "syntax_error"}]
        })

    walker = FieldReferenceWalker(ast, dialect)
    result = walker.walk()

    # Convert sets to lists for JSON serialization
    result["used_fields"] = list(result["used_fields"])
    result["errors"] = list(result["errors"])

    return json.dumps(result, default=_json_default)


def _json_default(obj):
    """JSON serializer for objects not serializable by default json code"""
    if isinstance(obj, set):
        return list(obj)
    if isinstance(obj, frozenset):
        return list(obj)
    raise TypeError(f"Object of type {type(obj)} is not JSON serializable")


class FieldReferenceWalker:
    """
    Walks SQLGlot AST to extract field references matching Macaw's output format.

    Key concepts:
    - sources: Nested list of source tables/subqueries. Outer list = scope levels,
               inner list = same-scope sources (FROM + JOINs).
    - withs: Set of CTE definitions, progressively built.
    """

    def __init__(self, ast, dialect):
        self.ast = ast
        self.dialect = dialect

    def walk(self):
        """Main entry point - returns {used_fields, returned_fields, errors}"""
        return self._process_query(self.ast, outside_sources=[], withs={})

    def _process_query(self, expr, outside_sources, withs):
        """Process a query node (SELECT, UNION, etc.)"""
        if isinstance(expr, exp.Select):
            return self._process_select(expr, outside_sources, withs)
        elif isinstance(expr, exp.Union):
            return self._process_union(expr, outside_sources, withs)
        else:
            # Unknown query type
            return {
                "used_fields": set(),
                "returned_fields": [],
                "errors": {self._syntax_error()}
            }

    def _process_ctes(self, query_expr, outside_sources, withs):
        """Return withs with the CTEs of query_expr (a SELECT or UNION) added, and the frozen errors of their bodies."""
        errors = set()  # Set of frozen errors for deduplication

        # Handle CTEs (WITH clause)
        local_withs = dict(withs)
        with_clause = query_expr.args.get("with_")
        if with_clause:
            is_recursive = with_clause.args.get("recursive")
            for cte in with_clause.expressions:
                cte_name = cte.alias
                cte_body = cte.this

                if is_recursive and isinstance(cte_body, exp.Union):
                    # For recursive CTEs with UNION, process the base case first
                    # to get the returned_fields structure, then process the full body.
                    # The base case is the left side of the UNION.
                    base_result = self._process_query(cte_body.left, outside_sources, local_withs)

                    # Now add the CTE to local_withs with the base case's returned_fields
                    # so the recursive part can reference it.
                    # Mark it as the "current CTE" so we can detect self-references.
                    local_withs[cte_name] = {
                        "names": {"table": cte_name, "table_alias": cte_name},
                        "returned_fields": base_result["returned_fields"],
                        "used_fields": base_result["used_fields"],
                        "errors": base_result["errors"],
                        "is_recursive_cte": True  # Marker survives JOIN aliasing
                    }

                    # Process the full CTE body (UNION) with the CTE now available
                    cte_result = self._process_query(cte_body, outside_sources, local_withs)

                    # Keep is_recursive_cte flag in final entry
                    local_withs[cte_name] = {
                        "names": {"table": cte_name},
                        "returned_fields": cte_result["returned_fields"],
                        "used_fields": cte_result["used_fields"],
                        "errors": cte_result["errors"],
                        "is_recursive_cte": True
                    }
                else:
                    # Non-recursive CTE - just process normally
                    cte_result = self._process_query(cte_body, outside_sources, local_withs)

                    local_withs[cte_name] = {
                        "names": {"table": cte_name},
                        "returned_fields": cte_result["returned_fields"],
                        "used_fields": cte_result["used_fields"],
                        "errors": cte_result["errors"]
                    }
                # cte_result["errors"] is a list of dicts, freeze them for set membership
                for e in cte_result["errors"]:
                    errors.add(self._freeze_field(e) if isinstance(e, dict) else e)

        return local_withs, errors

    def _process_select(self, select_expr, outside_sources, withs):
        """Process a SELECT statement."""
        local_withs, errors = self._process_ctes(select_expr, outside_sources, withs)

        # Build local sources from FROM + JOINs
        local_sources = self._build_sources(select_expr, outside_sources, local_withs)
        combined_sources = [local_sources] + outside_sources

        # Process returned fields (SELECT clause)
        returned_fields = []
        for select_item in select_expr.expressions:
            fields = self._find_returned_fields(select_item, combined_sources, local_withs)
            for field_result in fields:
                if "col" in field_result:
                    returned_fields.append(field_result["col"])
                if "errors" in field_result:
                    errors.update(field_result["errors"])

        # Build sources including SELECT aliases for ORDER BY resolution
        # SELECT aliases should be a separate scope level from table sources,
        # so that source_columns properly nests [select_aliases] [table_sources]
        select_source = {
            "names": None,
            "returned_fields": [f for f in returned_fields if f.get("alias")],
            "used_fields": set(),
            "errors": set()
        }
        sources_with_select = [[select_source]] + [local_sources] + outside_sources

        # Process used fields
        used_fields = set()

        # SELECT clause (references in expressions, not the returned columns themselves)
        for select_item in select_expr.expressions:
            for field_result in self._find_used_fields(select_item, combined_sources, local_withs):
                if "col" in field_result:
                    used_fields.add(self._freeze_field(field_result["col"]))
                if "errors" in field_result:
                    errors.update(field_result["errors"])

        # WHERE clause (include select aliases for lineage tracking, matching Macaw)
        where = select_expr.args.get("where")
        if where:
            for field_result in self._find_used_fields(where, sources_with_select, local_withs):
                if "col" in field_result:
                    used_fields.add(self._freeze_field(field_result["col"]))
                if "errors" in field_result:
                    errors.update(field_result["errors"])

        # JOIN ON conditions (include select aliases for lineage tracking, matching Macaw)
        for join in self._joins(select_expr):
            on_clause = join.args.get("on")
            if on_clause:
                for field_result in self._find_used_fields(on_clause, sources_with_select, local_withs):
                    if "col" in field_result:
                        used_fields.add(self._freeze_field(field_result["col"]))
                    if "errors" in field_result:
                        errors.update(field_result["errors"])

        # GROUP BY
        group = select_expr.args.get("group")
        if group:
            for field_result in self._find_used_fields(group, sources_with_select, local_withs):
                if "col" in field_result:
                    used_fields.add(self._freeze_field(field_result["col"]))
                if "errors" in field_result:
                    errors.update(field_result["errors"])

        # ORDER BY (can reference SELECT aliases)
        order = select_expr.args.get("order")
        if order:
            for field_result in self._find_used_fields(order, sources_with_select, local_withs):
                if "col" in field_result:
                    used_fields.add(self._freeze_field(field_result["col"]))
                if "errors" in field_result:
                    errors.update(field_result["errors"])

        # HAVING clause
        having = select_expr.args.get("having")
        if having:
            for field_result in self._find_used_fields(having, sources_with_select, local_withs):
                if "col" in field_result:
                    used_fields.add(self._freeze_field(field_result["col"]))
                if "errors" in field_result:
                    errors.update(field_result["errors"])

        # Include used_fields from local sources (CTEs)
        for source in local_sources:
            for field in source.get("used_fields", set()):
                if isinstance(field, dict):
                    used_fields.add(self._freeze_field(field))
                else:
                    used_fields.add(field)

        # Include used_fields from CTEs
        for cte_source in local_withs.values():
            for field in cte_source.get("used_fields", set()):
                if isinstance(field, dict):
                    used_fields.add(self._freeze_field(field))
                else:
                    used_fields.add(field)

        return {
            "used_fields": [self._unfreeze_field(f) for f in used_fields],
            "returned_fields": returned_fields,
            "errors": [self._unfreeze_field(e) for e in errors]
        }

    def _process_union(self, union_expr, outside_sources, withs):
        """Process UNION/INTERSECT/EXCEPT - creates composite_field for returned columns."""
        local_withs, all_errors = self._process_ctes(union_expr, outside_sources, withs)
        left_result = self._process_query(union_expr.left, outside_sources, local_withs)
        right_result = self._process_query(union_expr.right, outside_sources, local_withs)

        # Combine used_fields
        used_fields = set()
        for f in left_result["used_fields"]:
            used_fields.add(self._freeze_field(f) if isinstance(f, dict) else f)
        for f in right_result["used_fields"]:
            used_fields.add(self._freeze_field(f) if isinstance(f, dict) else f)

        # Create composite returned_fields
        returned_fields = []
        left_fields = left_result["returned_fields"]
        right_fields = right_result["returned_fields"]

        for i in range(max(len(left_fields), len(right_fields))):
            left_field = left_fields[i] if i < len(left_fields) else None
            right_field = right_fields[i] if i < len(right_fields) else None

            if left_field:
                alias = left_field.get("alias") or left_field.get("column")
            elif right_field:
                alias = right_field.get("alias") or right_field.get("column")
            else:
                alias = None

            member_fields = []
            if left_field:
                member_fields.append(left_field)
            if right_field:
                member_fields.append(right_field)

            returned_fields.append({
                "type": "composite_field",
                "alias": alias,
                "member_fields": member_fields
            })

        for e in left_result["errors"]:
            if isinstance(e, dict):
                all_errors.add(self._freeze_field(e))
            else:
                all_errors.add(e)
        for e in right_result["errors"]:
            if isinstance(e, dict):
                all_errors.add(self._freeze_field(e))
            else:
                all_errors.add(e)

        return {
            "used_fields": [self._unfreeze_field(f) for f in used_fields],
            "returned_fields": returned_fields,
            "errors": [self._unfreeze_field(e) for e in all_errors]
        }

    def _build_sources(self, select_expr, outside_sources, withs):
        """Build source list from FROM clause and JOINs.

        Note: Macaw processes JOINs first, then appends FROM at the end.
        This affects the order when expanding wildcards.
        """
        sources = []

        # Process JOINs first (matching Macaw's order)
        items = [join.this for join in select_expr.args.get("joins", [])]

        # Then append FROM clause at the end
        from_clause = select_expr.args.get("from_")
        if from_clause:
            items.append(from_clause.this)

        for item in items:
            for source_expr in self._source_items(item):
                source = self._process_source(source_expr, outside_sources, withs)
                if source:
                    sources.append(source)

        return sources

    @staticmethod
    def _parenthesized_join(source_expr):
        """The node inside the parentheses when `source_expr` is a parenthesized join without an alias,
        `(a JOIN b ON ...)`, or one table in parentheses, `(a)`, else None. The node is the first item inside and holds
        the JOINs. An alias on the parentheses hides the names of the tables inside, so such a join is not one of
        these."""
        if (
            isinstance(source_expr, exp.Subquery)
            and not source_expr.alias
            and isinstance(source_expr.this, (exp.Table, exp.Subquery))
        ):
            return source_expr.this
        return None

    def _source_items(self, source_expr):
        """The tables and subqueries a query can name through `source_expr`, the item of a FROM or JOIN: the item
        itself, or the items inside it when it is a parenthesized join without an alias, its JOINs first."""
        inner = self._parenthesized_join(source_expr)
        if inner is None:
            return [source_expr]
        items = []
        for join in inner.args.get("joins") or []:
            items.extend(self._source_items(join.this))
        items.extend(self._source_items(inner))
        return items

    def _inner_joins(self, source_expr):
        """The JOINs inside `source_expr`, at any depth, when it is a parenthesized join without an alias, else
        none."""
        inner = self._parenthesized_join(source_expr)
        if inner is None:
            return []
        joins = []
        for join in inner.args.get("joins") or []:
            joins.append(join)
            joins.extend(self._inner_joins(join.this))
        joins.extend(self._inner_joins(inner))
        return joins

    def _joins(self, select_expr):
        """The JOINs of `select_expr`, those inside its parenthesized joins included."""
        joins = []
        for join in select_expr.args.get("joins", []):
            joins.append(join)
            joins.extend(self._inner_joins(join.this))
        from_clause = select_expr.args.get("from_")
        if from_clause:
            joins.extend(self._inner_joins(from_clause.this))
        return joins

    def _process_source(self, source_expr, outside_sources, withs):
        """Process a source (table, subquery, or CTE reference)."""
        # Check for table functions first (UDTF or any UDTF subclass like GenerateSeries)
        # Note: isinstance checks for subclasses too, so exp.UDTF catches GenerateSeries
        if isinstance(source_expr, exp.UDTF):
            # Table function (GENERATE_SERIES, etc.)
            alias = source_expr.alias
            return {
                "names": {"table_alias": alias} if alias else None,
                "returned_fields": [{"type": "unknown_columns"}],
                "used_fields": set(),
                "errors": set()
            }

        if isinstance(source_expr, exp.Table):
            table_name = source_expr.name
            table_alias = source_expr.alias

            # Check if it's a CTE reference
            if table_name in withs:
                cte_data = withs[table_name]
                cte_table_info = {"table": table_name}
                if table_alias:
                    cte_table_info["table_alias"] = table_alias
                cte_source = dict(cte_data)
                cte_source["names"] = cte_table_info
                return cte_source

            # A table with empty name but an alias might be a table function result
            # that SQLGlot didn't recognize. Treat as unknown_columns.
            if not table_name and table_alias:
                return {
                    "names": {"table_alias": table_alias},
                    "returned_fields": [{"type": "unknown_columns"}],
                    "used_fields": set(),
                    "errors": set()
                }

            # A table with empty name whose 'this' is a function is a table function
            # that SQLGlot parsed as Table instead of UDTF (e.g., my_function(1, 100))
            if not table_name and isinstance(source_expr.this, exp.Func):
                alias = source_expr.alias
                return {
                    "names": {"table_alias": alias} if alias else None,
                    "returned_fields": [{"type": "unknown_columns"}],
                    "used_fields": set(),
                    "errors": set()
                }

            # Real table
            table_info = {"table": table_name}
            if source_expr.db:
                table_info["schema"] = source_expr.db
            if source_expr.catalog:
                table_info["database"] = source_expr.catalog
            if table_alias:
                table_info["table_alias"] = table_alias

            return {
                "names": table_info,
                "returned_fields": [{"type": "all_columns", "table": table_info}],
                "used_fields": set(),
                "errors": set()
            }

        elif isinstance(source_expr, exp.Subquery):
            subquery_result = self._process_query(source_expr.this, outside_sources, withs)
            alias = source_expr.alias
            subquery_result["names"] = {"table_alias": alias} if alias else None
            return subquery_result

        return None

    def _find_returned_fields(self, expr, sources, withs):
        """Find returned fields from a SELECT expression."""
        # Handle aliases
        if isinstance(expr, exp.Alias):
            inner_results = self._find_returned_fields(expr.this, sources, withs)
            alias = expr.alias
            for result in inner_results:
                if "col" in result:
                    # Shallow-copy before overwriting alias — the same dict may
                    # be referenced as a source-column by other scopes. Mutating
                    # it replaces the inner alias (e.g. "datum") with the outer
                    # alias (e.g. "b"), breaking column resolution upstream.
                    result["col"] = dict(result["col"])
                    result["col"]["alias"] = alias
            return inner_results

        # Unqualified wildcard: SELECT *
        if isinstance(expr, exp.Star):
            results = []
            if sources and sources[0]:
                for source in sources[0]:
                    for field in source.get("returned_fields", []):
                        results.append({"col": field})
            return results

        # Column reference (including table.*)
        if isinstance(expr, exp.Column):
            column_name = expr.name
            table_ref = self._column_qualifier(expr)

            # Table wildcard: SELECT t.*
            if column_name == "*":
                if table_ref:
                    source = self._find_source({"table": table_ref}, sources)
                    if source:
                        return [{"col": field} for field in source.get("returned_fields", [])]
                    else:
                        return [{"errors": {self._missing_table_alias_error(table_ref)}}]
                return []

            # Regular column
            return self._get_column(sources, expr, return_table_matches=True)

        # Subquery in SELECT
        if isinstance(expr, exp.Subquery):
            subquery_result = self._process_query(expr.this, sources, withs)
            # Single-column subquery returns that column
            if subquery_result["returned_fields"]:
                return [{"col": subquery_result["returned_fields"][0]}]
            return []

        # Everything else is a custom field (function, case, binary expression, etc.). It does not list the fields it
        # reads: those are in the query's used_fields, and a copy in each field that reads it grows with each level.
        alias = expr.alias if hasattr(expr, "alias") and expr.alias else None
        return [{
            "col": {
                "type": "custom_field",
                "alias": alias,
            }
        }]

    def _find_used_fields(self, expr, sources, withs):
        """Find fields used in an expression (WHERE, JOIN ON, etc.)."""
        if expr is None:
            return []

        # Column reference
        if isinstance(expr, exp.Column):
            column_name = expr.name
            table_ref = self._column_qualifier(expr)

            # Table wildcard: t.* - expand to actual fields from source
            if column_name == "*" and table_ref:
                source = self._find_source({"table": table_ref}, sources)
                if source:
                    # Expand wildcard to the actual fields from this source
                    # But skip all_columns and unknown_columns markers -
                    # they don't represent specific used columns
                    results = []
                    for field in source.get("returned_fields", []):
                        ftype = field.get("type")
                        if ftype not in ("all_columns", "unknown_columns"):
                            results.append({"col": field})
                    return results
                # Bad table ref - return empty, error is tracked in _find_returned_fields
                # Don't create a column entry for "*"
                return []

            return self._get_column(sources, expr, return_table_matches=False)

        # Star/wildcard - no used fields
        if isinstance(expr, exp.Star):
            return []

        # Subquery
        if isinstance(expr, exp.Subquery):
            subquery_result = self._process_query(expr.this, sources, withs)
            results = []
            for field in subquery_result["used_fields"]:
                results.append({"col": field})
            return results

        # SELECT in expression context
        if isinstance(expr, exp.Select):
            select_result = self._process_query(expr, sources, withs)
            results = []
            for field in select_result["used_fields"]:
                results.append({"col": field})
            return results

        # Alias - recurse into the aliased expression
        # Only propagate alias if the Alias directly wraps a Column.
        # For complex expressions (functions, etc.), the alias belongs to the
        # expression result, not to the columns used inside.
        if isinstance(expr, exp.Alias):
            results = self._find_used_fields(expr.this, sources, withs)
            # Only add alias if this Alias directly wraps a Column
            if isinstance(expr.this, exp.Column):
                alias = expr.alias
                for result in results:
                    if "col" in result:
                        # Copy before setting the alias, as _find_returned_fields does: the same dict can be
                        # shared with another select item (e.g. `u.a AS b, u.a`), which would take this alias too.
                        result["col"] = dict(result["col"])
                        result["col"]["alias"] = alias
            return results

        # Binary expressions (AND, OR, =, <, >, etc.)
        if isinstance(expr, exp.Binary):
            left = self._find_used_fields(expr.left, sources, withs)
            right = self._find_used_fields(expr.right, sources, withs)
            return left + right

        # Unary expressions (NOT, -, etc.)
        if isinstance(expr, exp.Unary):
            return self._find_used_fields(expr.this, sources, withs)

        # CASE expression
        if isinstance(expr, exp.Case):
            results = []
            # CASE <expr> WHEN...
            if expr.this:
                results.extend(self._find_used_fields(expr.this, sources, withs))
            # WHEN conditions and THEN values
            for ifs in expr.args.get("ifs", []):
                results.extend(self._find_used_fields(ifs.this, sources, withs))
                results.extend(self._find_used_fields(ifs.args.get("true"), sources, withs))
            # ELSE
            if expr.args.get("default"):
                results.extend(self._find_used_fields(expr.args["default"], sources, withs))
            return results

        # BETWEEN
        if isinstance(expr, exp.Between):
            results = []
            results.extend(self._find_used_fields(expr.this, sources, withs))
            results.extend(self._find_used_fields(expr.args.get("low"), sources, withs))
            results.extend(self._find_used_fields(expr.args.get("high"), sources, withs))
            return results

        # IS NULL / IS NOT NULL
        if isinstance(expr, (exp.Is,)):
            return self._find_used_fields(expr.this, sources, withs)

        # IN expression
        if isinstance(expr, exp.In):
            results = self._find_used_fields(expr.this, sources, withs)
            for item in expr.expressions:
                results.extend(self._find_used_fields(item, sources, withs))
            return results

        # EXISTS
        if isinstance(expr, exp.Exists):
            return self._find_used_fields(expr.this, sources, withs)

        # Functions
        if isinstance(expr, exp.Func):
            results = []
            for arg in expr.args.values():
                if isinstance(arg, list):
                    for item in arg:
                        results.extend(self._find_used_fields(item, sources, withs))
                elif isinstance(arg, exp.Expression):
                    results.extend(self._find_used_fields(arg, sources, withs))
            return results

        # Window functions
        if isinstance(expr, exp.Window):
            results = []
            results.extend(self._find_used_fields(expr.this, sources, withs))
            # PARTITION BY
            partition = expr.args.get("partition_by")
            if partition:
                for part in partition:
                    results.extend(self._find_used_fields(part, sources, withs))
            # ORDER BY within window
            order = expr.args.get("order")
            if order:
                results.extend(self._find_used_fields(order, sources, withs))
            return results

        # ORDER BY clause
        if isinstance(expr, exp.Order):
            results = []
            for ordered in expr.expressions:
                results.extend(self._find_used_fields(ordered.this, sources, withs))
            return results

        # GROUP BY clause
        if isinstance(expr, exp.Group):
            results = []
            for item in expr.expressions:
                results.extend(self._find_used_fields(item, sources, withs))
            return results

        # Ordered (for ORDER BY items)
        if isinstance(expr, exp.Ordered):
            return self._find_used_fields(expr.this, sources, withs)

        # Cast
        if isinstance(expr, exp.Cast):
            return self._find_used_fields(expr.this, sources, withs)

        # Paren (parenthesized expression)
        if isinstance(expr, exp.Paren):
            return self._find_used_fields(expr.this, sources, withs)

        # Interval, Literal, etc. - no columns
        if isinstance(expr, (exp.Literal, exp.Interval, exp.DataType, exp.Boolean)):
            return []

        # Identifier (column name without table) - treat as column
        if isinstance(expr, exp.Identifier):
            # Create a fake column to reuse column resolution
            fake_col = exp.Column(this=expr)
            return self._get_column(sources, fake_col, return_table_matches=False)

        # Fallback: try to walk children
        results = []
        for child in expr.iter_expressions():
            results.extend(self._find_used_fields(child, sources, withs))
        return results

    def _get_column(self, sources, column_expr, return_table_matches):
        """Get column reference with source resolution."""
        column_name = column_expr.name
        table_ref = self._column_qualifier(column_expr)

        # Find valid sources
        if table_ref:
            source = self._find_source({"table": table_ref}, sources)
            valid_sources = [[source]] if source else [[]]
        else:
            valid_sources = sources

        # Build source_columns (nested list of possible sources)
        # Pass through returned_fields from all sources (matching Macaw behavior).
        # This preserves lineage back to original tables through CTEs/subqueries.
        source_columns = []
        for scope_sources in valid_sources:
            if isinstance(scope_sources, list):
                scope_fields = []
                for source in scope_sources:
                    if source and self._source_might_have_column(source, column_name, table_ref):
                        returned_fields = source.get("returned_fields", [])
                        scope_fields.extend(returned_fields)
                if scope_fields:
                    source_columns.append(scope_fields)

        # Check for direct column match in source_columns (matching Macaw)
        # Search in (first source_columns), not in the raw returned_fields
        source_column = None
        if source_columns:
            for field in source_columns[0]:
                field_name = field.get("alias") or field.get("column")
                if field_name and field_name.lower() == column_name.lower():
                    source_column = field
                    break

        # Check for table alias match (SELECT o FROM (SELECT * FROM orders) AS o)
        if not source_column and not table_ref:
            for scope_sources in valid_sources:
                if isinstance(scope_sources, list):
                    for source in scope_sources:
                        if source:
                            names = source.get("names", {})
                            table_alias = names.get("table_alias") if names else None
                            table_name = names.get("table") if names else None
                            if table_alias and table_alias.lower() == column_name.lower():
                                if return_table_matches:
                                    return [{
                                        "col": {
                                            "type": "custom_field",
                                            "alias": column_name,
                                        }
                                    }]
                                else:
                                    # Table alias match but not returning table matches - empty result
                                    return []
                            if table_name and table_name.lower() == column_name.lower():
                                if return_table_matches:
                                    return [{
                                        "col": {
                                            "type": "custom_field",
                                            "alias": column_name,
                                        }
                                    }]
                                else:
                                    # Table name match but not returning table matches - empty result
                                    return []

        # Direct column match handling
        # The source_columns in single_column entries already point to the correct source.
        # For custom_field (computed columns like "0 AS level"), we need to create a
        # single_column reference pointing to the source (e.g., the CTE).
        if source_column:
            col_type = source_column.get("type")
            if col_type == "single_column":
                # For recursive CTE self-references (like h.id in recursive CTE),
                # create a CTE reference. For non-recursive CTEs, pass through the
                # matched column (which already has correct source_columns).
                if table_ref and not return_table_matches:
                    source = self._find_source({"table": table_ref}, valid_sources)
                    # Only create CTE reference for RECURSIVE CTEs
                    if source and source.get("is_recursive_cte"):
                        names = source.get("names") or {}
                        table_info = {"table": names.get("table", table_ref)}
                        if names.get("table_alias"):
                            table_info["table_alias"] = names["table_alias"]
                        return [{
                            "col": {
                                "type": "single_column",
                                "column": column_name,
                                "alias": None,
                                "source_columns": [[{"type": "all_columns", "table": table_info}]]
                            }
                        }]
                # For non-recursive CTEs and other cases: pass through matched column
                result_col = dict(source_column)
                # For unqualified reference with multiple scopes: use multi-level source_columns
                if not table_ref and len(source_columns) > 1:
                    result_col["source_columns"] = source_columns
                return [{"col": result_col}]
            elif col_type == "custom_field":
                # Custom field has no source_columns (it's a computed expression).
                # For recursive CTE self-references (like h.level in recursive CTE):
                #   Create single_column with CTE reference
                # For other CTE references (like m.month referencing non-recursive CTE):
                #   Pass through custom_field to preserve structure
                #
                # Detection: is_recursive_cte flag is set during CTE processing
                if table_ref:
                    source = self._find_source({"table": table_ref}, valid_sources)
                    if source and source.get("is_recursive_cte"):
                        names = source.get("names") or {}
                        table_info = {"table": names.get("table", table_ref)}
                        if names.get("table_alias"):
                            table_info["table_alias"] = names["table_alias"]
                        source_ref = [[{"type": "all_columns", "table": table_info}]]
                        return [{
                            "col": {
                                "type": "single_column",
                                "column": column_name,
                                "alias": None,
                                "source_columns": source_ref
                            }
                        }]
                # Copy before returning — callers may mutate the alias
                # (e.g. _find_returned_fields sets alias for outer SELECT AS),
                # and source_column is shared with the source's returned_fields.
                return [{"col": dict(source_column)}]
            # For composite_field, etc.: return as-is to preserve structure
            else:
                return [{"col": source_column}]

        # No direct match - return single_column with source_columns
        errors = set()
        if not source_columns or not any(source_columns):
            # No potential sources found
            if table_ref:
                # Table qualifier doesn't exist - return error only, no col spec
                # (Returning a col with empty source_columns would cause Clojure's
                # resolve-field to generate a redundant missing-column error)
                return [{"errors": {self._missing_table_alias_error(table_ref)}}]
            else:
                errors.add(self._missing_column_error(column_name))

        return [{
            "col": {
                "type": "single_column",
                "column": column_name,
                "alias": None,
                "source_columns": source_columns
            },
            "errors": errors
        }]

    def _column_qualifier(self, column):
        """
        The table qualifier of `column`, spelled as the sources of a scope name their tables.

        SQLGlot reads the T-SQL temp table `[#t]` in a FROM clause as the table `t` flagged temporary, but keeps `#t` as
        the name of the same bracket-quoted qualifier in `[#t].col`. The prefix is dropped here so the two match.
        """
        table_ref = column.table
        if self.dialect == "tsql":
            return table_ref.lstrip("#")
        return table_ref

    def _find_source(self, search, sources):
        """Find a source matching the search criteria."""
        for scope_sources in sources:
            if isinstance(scope_sources, list):
                for source in scope_sources:
                    if source and self._table_matches(search, source.get("names", {})):
                        return source
        return None

    def _table_matches(self, search, table_names):
        """Check if search criteria match table names."""
        if not table_names:
            return False
        search_table = search.get("table")
        search_schema = search.get("schema")
        search_database = search.get("database")

        # Match by alias first (if no schema/database in search)
        if search_table and not search_schema and not search_database:
            if table_names.get("table_alias") == search_table:
                return True

        # Match by table/schema/database
        if search_table and search_table != table_names.get("table"):
            return False
        if search_schema and search_schema != table_names.get("schema"):
            return False
        if search_database and search_database != table_names.get("database"):
            return False

        return search_table == table_names.get("table")

    def _source_might_have_column(self, source, column_name, table_ref):
        """Check if a source might contain a column."""
        if not source:
            return False

        # If table ref specified, check if it matches (case-insensitive since
        # SQLGlot may lowercase identifiers)
        if table_ref:
            names = source.get("names", {})
            if names:
                table_alias = names.get("table_alias")
                table_name = names.get("table")
                if table_alias and table_alias.lower() == table_ref.lower():
                    return True
                if table_name and table_name.lower() == table_ref.lower():
                    return True
            return False

        # No table ref - source might have column
        return True

    def _freeze_field(self, field):
        """Convert a field dict to a hashable frozenset for use in sets."""
        if field is None:
            return None
        if isinstance(field, (str, int, float, bool)):
            return field
        if isinstance(field, frozenset):
            return field
        if isinstance(field, set):
            return frozenset(self._freeze_field(item) for item in field)
        if isinstance(field, (list, tuple)):
            return tuple(self._freeze_field(item) for item in field)
        if isinstance(field, dict):
            items = []
            for k, v in field.items():
                items.append((k, self._freeze_field(v)))
            return frozenset(items)
        return field

    def _unfreeze_field(self, frozen):
        """Convert a frozen field back to a dict."""
        if frozen is None:
            return None
        if isinstance(frozen, (str, int, float, bool)):
            return frozen

        # frozenset of tuples -> dict
        if isinstance(frozen, frozenset):
            # Check if it looks like a dict (frozenset of 2-tuples)
            try:
                items = list(frozen)
                if items and all(isinstance(item, tuple) and len(item) == 2 for item in items):
                    # It's a frozen dict
                    result = {}
                    for k, v in items:
                        result[k] = self._unfreeze_field(v)
                    return result
                else:
                    # It's a frozen set of items
                    return [self._unfreeze_field(item) for item in frozen]
            except:
                return [self._unfreeze_field(item) for item in frozen]

        # tuple -> list
        if isinstance(frozen, tuple):
            return [self._unfreeze_field(item) for item in frozen]

        # list -> list (recursively unfreeze items)
        if isinstance(frozen, list):
            return [self._unfreeze_field(item) for item in frozen]

        # dict -> dict (recursively unfreeze values)
        if isinstance(frozen, dict):
            return {k: self._unfreeze_field(v) for k, v in frozen.items()}

        return frozen

    def _syntax_error(self):
        """Create a syntax error."""
        return frozenset([("type", "syntax_error")])

    def _missing_table_alias_error(self, table_name):
        """Create a missing table alias error."""
        return frozenset([("type", "missing_table_alias"), ("table", table_name)])

    def _missing_column_error(self, column_name):
        """Create a missing column error."""
        return frozenset([("type", "missing_column"), ("column", column_name)])

#############################################################################
# Transpile sql
#############################################################################

_METABASE_TEMPLATE_RE = re.compile(r"\{\{|\[\[")

def has_metabase_templates(sql: str) -> bool:
    """Detect if SQL contains any Metabase template syntax.

    Metabase templates include:
    - {{variable}} - basic variables
    - {{#model_id}} - model references
    - {{snippet: name}} - SQL snippets
    - [[optional clause]] - optional filter clauses

    We skip validation for templated queries because accurately normalizing
    all template types for parsing is brittle. For example, model references
    can appear as subqueries in CTEs or EXISTS clauses, not just FROM clauses.
    """
    return bool(_METABASE_TEMPLATE_RE.search(sql))

# Reserved words that cannot appear as bare identifiers in the target dialect, for the
# dialects whose sqlglot generator ships an empty RESERVED_KEYWORDS set. Sourced from the
# vendors' reserved-word documentation. Dialects absent here fall back to sqlglot's own
# per-dialect generator set; where that is empty too (e.g. SQLite, whose double-quote
# quirk turns an unresolved quoted identifier into a string literal), identifiers pass
# through untouched and the warehouse reports its own error.
_DIALECT_RESERVED = {
    'postgres': frozenset("""
        all analyse analyze and any array as asc asymmetric authorization binary both case
        cast check collate collation column concurrently constraint create cross
        current_catalog current_date current_role current_schema current_time
        current_timestamp current_user default deferrable desc distinct do else end except
        false fetch for foreign freeze from full grant group having ilike in initially
        inner intersect into is isnull join lateral leading left like limit localtime
        localtimestamp natural not notnull null offset on only or order outer overlaps
        placing primary references returning right select session_user similar some
        symmetric system_user table tablesample then to trailing true union unique user
        using variadic verbose when where window with
    """.split()),
    'snowflake': frozenset("""
        account all alter and any as between by case cast check column connect connection
        constraint create cross current current_date current_time current_timestamp
        current_user database delete distinct drop else exists false following for from
        full grant group gscluster having ilike in increment inner insert intersect into
        is issue join lateral left like localtime localtimestamp minus natural not null
        of on or order organization qualify regexp revoke right rlike row rows sample
        schema select set some start table tablesample then to trigger true try_cast
        union unique update using values view when whenever where with
    """.split()),
    'oracle': frozenset("""
        access add all alter and any as asc audit between by char check cluster column
        column_value comment compress connect create current date decimal default delete
        desc distinct drop else exclusive exists file float for from grant group having
        identified immediate in increment index initial insert integer intersect into is
        level like lock long maxextents minus mlslabel mode modify nested_table_id noaudit
        nocompress not nowait null number of offline on online option or order pctfree
        prior public raw rename resource revoke row rowid rownum rows select session set
        share size smallint start successful synonym sysdate table then to trigger uid
        union unique update user validate values varchar varchar2 view whenever where with
    """.split()),
}

def _quote_reserved_identifiers(expression, dialect):
    """Quote identifiers that collide with the target dialect's reserved words.

    The identifier is folded first, the way the server would have folded the bare name,
    so the quoting never changes what it resolves to; it only stops the server from
    reading it as a keyword. Only words reserved in the specific target dialect are
    touched: a generic list would misfire, e.g. quoting `user` on SQLite, where USER is
    not a keyword and the quoted form of a nonexistent column silently becomes a string
    literal instead of an error.
    """
    # `dialect` may carry options (`postgres, normalization_strategy=lowercase`), so key off the class.
    reserved = (dialect.generator_class.RESERVED_KEYWORDS
                | _DIALECT_RESERVED.get(type(dialect).__name__.lower(), frozenset()))
    if reserved:
        for ident in expression.find_all(exp.Identifier):
            if not ident.quoted and ident.name.lower() in reserved:
                normalize_identifiers(ident, dialect=dialect)
                ident.set('quoted', True)
    return expression

def transpile_sql(sql: str, from_dialect: str = None, to_dialect: str = None):
    """Transpile sql string from one dialect to another.

    Identifiers keep the quoting they were written with: an unquoted identifier stays
    unquoted, so the database folds it exactly as it would have folded the input.
    Quoting everything (identify=True) would instead freeze the written casing, which
    breaks on dialects that fold unquoted identifiers (Snowflake uppercases, Postgres
    lowercases). The tradeoff runs the other way for objects created with quoted
    mixed-case names (ORMs emit CREATE TABLE "Orders"): those only resolve when the
    model also writes them quoted, since the bare name folds away from the stored one.
    The one exception to pass-through is an identifier that collides with the target
    dialect's reserved words: it is quoted, folded first so the quoting cannot change
    what it resolves to.

    Args:
        sql: SQL query string
        from_dialect: source sql dialect
        to_dialect: target sql dialect

    Returns:
        JSON string with keys transpiled_sql and status on success.
        On failure the object contains keys status and error_message, and reason
        'multiple_statements' when the SQL holds more than one statement.
    """
    result = {}
    if has_metabase_templates(sql):
        result['transpiled_sql'] = sql
        result['status'] = 'skipped'
        result['reason'] = 'contains_templates'
    elif not from_dialect or not to_dialect:
        result['transpiled_sql'] = sql
        result['status'] = 'skipped'
        result['reason'] = 'missing_dialect'
    else:
        try:
            write = sqlglot.Dialect.get_or_raise(to_dialect)
            expressions = _nonempty_statements(sqlglot.parse(sql, read=from_dialect))

            if len(expressions) > 1:
                result['status'] = 'error'
                result['reason'] = 'multiple_statements'
                result['error_message'] = 'Multiple SQL statements are not supported. Please provide a single query.'
            else:
                ast = _quote_reserved_identifiers(expressions[0], write)
                result['transpiled_sql'] = write.generate(ast, copy=False, pretty=True)
                result['status'] = 'success'
        except Exception as e:
            result['status'] = 'error'
            result['error_message'] = e.args[0]

    return json.dumps(result)

def _placeholder_cast_offsets(sql: str, dialect: str = None):
    """The offsets in `sql`, ascending, at which `_split_placeholder_casts` puts a space: after the `?` of each
    `?::` token. Empty for Databricks, which reads `?::` itself, and for `sql` that does not tokenize."""
    if dialect == "databricks" or "?::" not in sql:
        return []
    try:
        tokens = sqlglot.tokenize(sql, read=dialect)
    except Exception:
        return []
    return [tok.start + 1 for tok in tokens if tok.token_type == sqlglot.TokenType.QDCOLON]


def _split_placeholder_casts(sql: str, dialect: str = None) -> str:
    """sqlglot's tokenizer treats `?::` as a single token in every dialect, but only Databricks'
    parser consumes it (the `expr?::type` try-cast operator). So a JDBC parameter followed by a
    cast (e.g. `select ?::text`) gets treated as this single token and fails to be parsed in every
    other dialect. To work around this we rewrite `?::` to `? ::` outside Databricks (#81373).
    """
    # Insert right-to-left so earlier offsets stay valid.
    for at in reversed(_placeholder_cast_offsets(sql, dialect)):
        sql = sql[:at] + " " + sql[at:]
    return sql


# Nodes that write, lock, or run something other than a query. A SELECT can hold some of these: `SELECT ... INTO`
# creates a table, `FOR UPDATE`/`FOR SHARE` take row locks, and Postgres lets a CTE body be a DELETE ... RETURNING.
# Spark and Hive's `SELECT TRANSFORM (...) USING '<command>'` pipes rows through a program on the cluster.
_NOT_READ_ONLY_NODES = (
    exp.DML, exp.DDL, exp.Into, exp.Lock, exp.Command, exp.Set, exp.Grant, exp.Revoke, exp.Drop, exp.Alter,
    exp.TruncateTable, exp.Transaction, exp.Commit, exp.Rollback, exp.Use, exp.Execute, exp.LoadData, exp.Kill,
    exp.Pragma, exp.Cache, exp.Uncache, exp.Refresh, exp.Analyze, exp.NextValueFor, exp.QueryTransform,
)

# Writes a SELECT can make through a built-in function. Advancing a sequence is one: sqlglot parses only the
# SQL-standard `NEXT VALUE FOR` as its own node; Postgres and Redshift spell it as a function, Oracle and Snowflake as
# a `.NEXTVAL` pseudo-column, and Snowflake also as the table function `TABLE(GETNEXTVAL(seq))`. Postgres large objects
# are another, and any role can create one by default. So is asking Postgres for the current transaction's id, which
# assigns one, and writing a message into the write-ahead log.
_WRITE_FUNCTIONS = frozenset(
    {
        # sequences
        "nextval", "setval", "getnextval",
        # Postgres large objects
        "lo_creat", "lo_create", "lo_from_bytea", "lo_put", "lowrite", "lo_truncate", "lo_truncate64", "lo_unlink",
        "lo_import", "lo_export",
        # Postgres transaction ids and the write-ahead log
        "txid_current", "pg_current_xact_id", "pg_logical_emit_message",
    }
)

# Built-in functions that reach past the query that calls them: they take a lock that can outlive it, change the
# session's settings, signal or stop another session, hold the connection waiting, or act outside the database.
_SESSION_EFFECT_FUNCTIONS = frozenset(
    {
        # Postgres advisory locks
        "pg_advisory_lock", "pg_advisory_lock_shared", "pg_try_advisory_lock", "pg_try_advisory_lock_shared",
        "pg_advisory_xact_lock", "pg_advisory_xact_lock_shared", "pg_try_advisory_xact_lock",
        "pg_try_advisory_xact_lock_shared", "pg_advisory_unlock", "pg_advisory_unlock_shared",
        "pg_advisory_unlock_all",
        # MySQL named locks
        "get_lock", "release_lock", "release_all_locks",
        # session settings and signals
        "set_config", "pg_notify", "pg_terminate_backend", "pg_cancel_backend", "pg_reload_conf",
        # Postgres dblink: a named connection stays open on the session
        "dblink_connect", "dblink_connect_u",
        # Snowflake: stop another session's work
        "system$cancel_query", "system$cancel_all_queries", "system$abort_session", "system$abort_transaction",
        # waiting
        "pg_sleep", "pg_sleep_for", "pg_sleep_until", "sleep", "benchmark", "sleepeachrow", "system$wait",
        "master_pos_wait", "source_pos_wait", "wait_for_executed_gtid_set", "wait_until_sql_thread_after_gtids",
        # running a program, Java code or a request outside the database
        "executable", "reflect", "java_method", "http_request", "system$send_email", "sys_exec", "sys_eval",
        # reading a file on the database server
        "load_file",
        # Postgres server administration: the write-ahead log, backups, replication slots, recovery, the log file
        "pg_switch_wal", "pg_switch_xlog", "pg_create_restore_point", "pg_backup_start", "pg_backup_stop",
        "pg_start_backup", "pg_stop_backup", "pg_promote", "pg_rotate_logfile", "pg_create_physical_replication_slot",
        "pg_create_logical_replication_slot", "pg_drop_replication_slot", "pg_wal_replay_pause",
        "pg_wal_replay_resume", "pg_export_snapshot",
    }
)

# Table functions that read from another server, a URL, object storage or the server's files. Their names are common
# words elsewhere (`url`, `file`, `mysql`), so each set applies only in its own dialect.
_DIALECT_SESSION_EFFECT_FUNCTIONS = {
    "clickhouse": frozenset(
        {
            "url", "urlcluster", "s3", "s3cluster", "gcs", "remote", "remotesecure", "mysql", "postgresql",
            "mongodb", "redis", "sqlite", "file", "filecluster", "hdfs", "hdfscluster", "azureblobstorage",
            "azureblobstoragecluster", "jdbc", "odbc", "deltalake", "iceberg", "hudi", "cosn", "oss", "hive",
            "cluster", "clusterallreplicas",
        }
    ),
    "duckdb": frozenset(
        {
            "read_csv", "read_csv_auto", "read_parquet", "parquet_scan", "read_json", "read_json_auto",
            "read_json_objects", "read_ndjson", "read_ndjson_auto", "read_ndjson_objects", "read_text", "read_blob",
            "read_xlsx", "sniff_csv", "glob", "iceberg_scan", "delta_scan",
        }
    ),
}


def _function_name(node: exp.Expression):
    """The lower-case name of the function `node` calls, or None when it is not a function call."""
    if isinstance(node, exp.Anonymous):
        return node.name.lower()
    # None of the names in `_SESSION_EFFECT_FUNCTIONS` has a node of its own today. This keeps the list working if a
    # sqlglot upgrade gives one of them its own node.
    if isinstance(node, exp.Func):
        return node.sql_name().lower()
    return None


def _session_effect_function(stmt: exp.Expression, dialect: str):
    """The name of the first function in `stmt` that is one of `_SESSION_EFFECT_FUNCTIONS`, or of the
    `_DIALECT_SESSION_EFFECT_FUNCTIONS` for `dialect`, or None."""
    names = _SESSION_EFFECT_FUNCTIONS | _DIALECT_SESSION_EFFECT_FUNCTIONS.get(dialect, frozenset())
    for node in stmt.walk():
        name = _function_name(node)
        if name in names:
            return name
    return None


def _external_table(stmt: exp.Expression, dialect: str) -> bool:
    """Whether `stmt` names a file or a URL as a table. DuckDB reads `FROM 'data.csv'` and `FROM "s3://b/x.parquet"`
    as the file at that path, and a name holding `.`, `/`, `\\` or `:` cannot be a plain table there unless quoted."""
    if dialect != "duckdb":
        return False
    return any(
        isinstance(node, exp.Table) and re.search(r"[./\\:]", node.name or "") is not None for node in stmt.walk()
    )


# Functions that take a SQL string and run it. The parser reads that string as an opaque literal, so a write, a lock,
# or a session change hidden inside it escapes the checks above: `query_to_xml('SELECT pg_advisory_lock(1)')` and
# `dblink_exec(conn, 'DELETE ...')` both read as a plain SELECT. The wrapper is refused whatever the string holds, so
# the string is never trusted. These names are distinctive, so matching across dialects costs no real query. Oracle's
# package functions (`dbms_xmlgen.getxml`, `utl_http.request`) are the same hazard but collapse to a bare name that
# could collide with an innocent column function, so they are left to the connection-level work instead.
_SQL_EXECUTING_FUNCTIONS = frozenset(
    {
        # Postgres query-to-xml family
        "query_to_xml", "query_to_xmlschema", "query_to_xml_and_xmlschema", "cursor_to_xml", "cursor_to_xmlschema",
        # Postgres full-text and tablefunc helpers that run a passed query
        "ts_stat", "ts_rewrite", "crosstab", "crosstab2", "crosstab3", "crosstab4", "connectby",
        # Postgres dblink
        "dblink", "dblink_exec", "dblink_send_query", "dblink_fetch", "dblink_open",
        # SQL Server linked-server and ad hoc access
        "openquery", "openrowset", "opendatasource",
        # BigQuery federated query
        "external_query",
        # Snowflake: run a SQL string as a table function
        "to_query",
    }
)


def _sql_executing_function(stmt: exp.Expression):
    """The name of the first function in `stmt` that is one of `_SQL_EXECUTING_FUNCTIONS`, or None."""
    for node in stmt.walk():
        name = _function_name(node)
        if name in _SQL_EXECUTING_FUNCTIONS:
            return name
        # Trino passes a query through to a connector's database with `TABLE(catalog.system.query(query => '...'))`.
        # The name `query` alone is too common to refuse, so it counts only under a `system` schema.
        if (
            isinstance(node, exp.Dot)
            and node.this.name.lower() == "system"
            and _function_name(node.expression) == "query"
        ):
            return "system.query"
    return None


def _dynamic_function_call(stmt: exp.Expression) -> bool:
    """Whether `stmt` calls a function named by Snowflake's `IDENTIFIER(...)`, as in `IDENTIFIER('f')(1)`."""
    # Name checks never see this name, a string or a variable, so the call is refused whatever it names.
    # Only the call form has an `expressions` arg, which holds the call's arguments, possibly none.
    # A table or column name such as `IDENTIFIER('t')` has no such arg.
    return any("expressions" in node.args for node in stmt.find_all(exp.DynamicIdentifier))


# SQL Server table hints that take update or exclusive locks, hold shared ones to the end of the transaction, or set
# the granularity of the locks taken (`ROWLOCK`, `PAGLOCK`). `NOLOCK`, `INDEX(...)` and the rest only steer how a plain
# read runs.
_LOCKING_TABLE_HINTS = frozenset(
    {"UPDLOCK", "XLOCK", "TABLOCK", "TABLOCKX", "HOLDLOCK", "SERIALIZABLE", "REPEATABLEREAD", "ROWLOCK", "PAGLOCK"}
)


def _writes_or_locks(node: exp.Expression) -> bool:
    if isinstance(node, _NOT_READ_ONLY_NODES):
        return True
    if isinstance(node, exp.Anonymous):
        return node.name.lower() in _WRITE_FUNCTIONS
    # MySQL assigns a user variable inside a SELECT with `@x := ...`, and the value outlives the query on a pooled
    # connection. A bare name on the left is a named argument instead, as in DuckDB and Postgres, and changes nothing.
    # The variable is searched for, not just checked for on top: a dotted name, `@x.y`, parses as a `Dot` around it.
    if isinstance(node, exp.PropertyEQ):
        return node.this.find(exp.Parameter) is not None
    if isinstance(node, exp.Column):
        return bool(node.table) and node.name.lower() == "nextval"
    if isinstance(node, exp.WithTableHint):
        return any(hint.name.upper() in _LOCKING_TABLE_HINTS for hint in node.expressions)
    # SQL Server still honours a hint written without WITH, `FROM t (TABLOCKX)`, which parses as a call to a
    # table-valued function named `t`.
    if isinstance(node, exp.Table) and isinstance(node.this, exp.Anonymous):
        return any(
            isinstance(arg, exp.Column) and not arg.table and arg.name.upper() in _LOCKING_TABLE_HINTS
            for arg in node.this.expressions
        )
    # After an alias, `FROM t a (XLOCK)` parses as a column list on the alias, and SQL Server reads it as a hint.
    # Only a plain table's alias counts: a derived table's column list, `(SELECT ...) d(a)`, names real columns.
    if isinstance(node, exp.Table) and isinstance(node.args.get("alias"), exp.TableAlias):
        return any(
            column.name.upper() in _LOCKING_TABLE_HINTS for column in node.args["alias"].args.get("columns") or []
        )
    return False


# Any other function with side effects, a user-defined one included, passes this check: `_SESSION_EFFECT_FUNCTIONS`
# names the built-in ones known to matter, and no list of names can be complete. Grants on the database credential
# are what keep such a function from writing. The read-only flag on the QP's connection does not on every driver:
# the Postgres driver applies it only to a transaction, and the QP runs a read under autocommit.
def _read_only(stmt: exp.Expression) -> bool:
    return not any(_writes_or_locks(node) for node in stmt.walk())


# Words that start a T-SQL statement. SQL Server ends a SELECT at one of them without a semicolon, while sqlglot
# reads a bare one as a table alias: `SELECT 1 FROM t EXEC('...')` parses as one SELECT and runs as two statements.
# All are reserved words there, so a query can only use one as a name inside brackets or quotes.
# `MERGE`, `FETCH` and `USE` are left out: they also appear in join hints, `OFFSET ... FETCH` and `USE HINT`.
_TSQL_STATEMENT_WORDS = frozenset(
    {
        "ALTER", "BACKUP", "BEGIN", "BULK", "CHECKPOINT", "CLOSE", "COMMIT", "CREATE", "DBCC", "DEALLOCATE",
        "DECLARE", "DELETE", "DENY", "DROP", "EXEC", "EXECUTE", "GOTO", "GRANT", "INSERT", "KILL", "OPEN", "PRINT",
        "RAISERROR", "READTEXT", "RECONFIGURE", "RESTORE", "REVERT", "REVOKE", "ROLLBACK", "SAVE", "SET", "SHUTDOWN",
        "THROW", "TRUNCATE", "UPDATE", "UPDATETEXT", "WAITFOR", "WRITETEXT",
    }
)

# Dialects whose server runs the body of a `/*! ... */` comment as SQL, and reads `--` as a comment only when
# whitespace or a control character follows it.
_MYSQL_FAMILY_DIALECTS = frozenset({"mysql", "mariadb", "singlestore", "starrocks", "doris", "tidb"})


# The token types of a string literal or a quoted name. A dollar-quoted string is a HEREDOC_STRING or a RAW_STRING.
_QUOTED_TOKEN_TYPES = frozenset(
    {
        sqlglot.TokenType.STRING,
        sqlglot.TokenType.NATIONAL_STRING,
        sqlglot.TokenType.BYTE_STRING,
        sqlglot.TokenType.RAW_STRING,
        sqlglot.TokenType.HEREDOC_STRING,
        sqlglot.TokenType.UNICODE_STRING,
        sqlglot.TokenType.HEX_STRING,
        sqlglot.TokenType.BIT_STRING,
        sqlglot.TokenType.IDENTIFIER,
    }
)


def _quoted_spans(sql: str, dialect: str):
    """`(start, end)` of each string literal and quoted name that sqlglot reads in `sql`, in order, `end` exclusive.
    Empty when `sql` does not tokenize."""
    try:
        tokens = sqlglot.tokenize(sql, read=dialect)
    except Exception:
        return []
    # After a command word such as SHOW or EXECUTE, sqlglot gives the rest of the statement as one STRING token whose
    # text is that SQL as written. Only a token that is longer in `sql` than its text, by its quotes, is quoted text.
    return [
        (token.start, token.end + 1)
        for token in tokens
        if token.token_type in _QUOTED_TOKEN_TYPES and token.end + 1 - token.start >= len(token.text) + 2
    ]


def _outside(pattern, sql: str, spans) -> bool:
    """Whether `pattern` matches in `sql` somewhere not wholly inside one of `spans`, which are in order."""
    i, n = 0, len(spans)
    for match in pattern.finditer(sql):
        while i < n and spans[i][1] < match.end():
            i += 1
        if i == n or match.start() < spans[i][0]:
            return True
    return False


_LONE_CARRIAGE_RETURN = re.compile(r"\r(?!\n)")
_EXECUTABLE_COMMENT = re.compile(r"/\*M?!")
# MySQL reads `--` as a comment before ASCII whitespace or a control character; this reports it before any control
# character but whitespace. Python's `\s` also matches non-ASCII spaces such as U+00A0, so the characters are spelled
# out.
_BARE_DASH_COMMENT = re.compile(r"--(?![ \t\n\r\f\v]|\Z)")


def _ambiguous_comment(sql: str, dialect: str, in_quotes: bool = False):
    """The name of a comment form in `sql` that sqlglot and some database read differently, so that text is a comment
    to one and SQL to the other, else None: "lone-carriage-return" in every dialect (a carriage return with no newline
    after it), and in the MySQL family "executable-comment" (`/*!` or `/*M!`) and "bare-dash-comment" (`--` before
    anything but ASCII whitespace or the end of `sql`; the server does not read such a `--` as the start of a comment,
    except before a control character, which is reported too). A form inside a string literal or a quoted name counts
    only when `in_quotes`, or when `sql` does not tokenize. The literals are those sqlglot reads: with
    `NO_BACKSLASH_ESCAPES` in its SQL mode, MySQL ends a literal at a quote after a backslash, where sqlglot does
    not."""
    forms = [("lone-carriage-return", _LONE_CARRIAGE_RETURN)]
    if dialect in _MYSQL_FAMILY_DIALECTS:
        forms += [("executable-comment", _EXECUTABLE_COMMENT), ("bare-dash-comment", _BARE_DASH_COMMENT)]
    forms = [(name, pattern) for name, pattern in forms if pattern.search(sql) is not None]
    if not forms:
        return None
    spans = [] if in_quotes else _quoted_spans(sql, dialect)
    for name, pattern in forms:
        if _outside(pattern, sql, spans):
            return name
    return None


# A `/*` with another `/*` before the next `*/`. The match is the first `/*`.
_NESTED_COMMENT = re.compile(r"/\*(?=(?:(?!\*/).)*?/\*)", re.DOTALL)


def _nested_comment(sql: str, dialect: str) -> bool:
    """Whether `sql` holds a `/* ... */` comment that holds a `/*`. For "postgres" the comment is looked for as
    Postgres reads `sql` with `standard_conforming_strings` on, which a data test sets before each statement. For any
    other dialect, any `/*` outside the string literals and quoted names sqlglot reads starts a comment, and the
    comment holds a `/*` when one comes before the next `*/`. A `/*` in a line comment starts a comment too."""
    if dialect == "postgres":
        return _postgres_nested_comment(sql)
    # sqlglot's reading of a comment that holds a `/*` does not make the spans wrong for this: before the first such
    # comment every comment ends at its first `*/`, for sqlglot and for the database, whether or not either nests.
    return _NESTED_COMMENT.search(sql) is not None and _outside(_NESTED_COMMENT, sql, _quoted_spans(sql, dialect))


def ambiguous_comment(sql: str, dialect: str = None) -> str:
    """The name of a comment form in `sql`, outside its string literals and quoted names, that sqlglot and some
    database read differently, or null, as JSON. The forms are those of `_ambiguous_comment` for `dialect`, and in
    every dialect "nested-comment": a `/* ... */` comment that holds a `/*` (`_nested_comment`). Some databases nest
    comments, and sqlglot does not end every such comment where they do."""
    form = _ambiguous_comment(sql, dialect)
    if form is None and _nested_comment(sql, dialect):
        form = "nested-comment"
    return json.dumps(form)


def unparsed_commands(sql: str, dialect: str = None) -> str:
    """The command word of each unparsed command in `sql`, in order, as a JSON array; empty when `sql` holds none.
    An unparsed command is a statement, or a part of one, that sqlglot keeps as text (`exp.Command`) and lists no
    table for: `CALL`, MySQL's `REPLACE INTO`, Postgres's `VACUUM`. The word is as sqlglot gives it, in upper case:
    `"LOCK TABLES"` for MySQL's `LOCK TABLES`, `"LOCK"` for Postgres's `LOCK TABLE`."""
    return json.dumps(
        [str(command.this) for ast in statements(sql, dialect) for command in ast.find_all(exp.Command)]
    )


def statement_types(sql: str, dialect: str = None) -> str:
    """The sqlglot expression type of each statement in `sql`, in order, as a JSON array of names such as "Select",
    "Insert" and "Drop"; the empty statements of `_nonempty_statements` are left out."""
    return json.dumps(
        [type(ast).__name__ for ast in _nonempty_statements(sqlglot.parse(sql, read=dialect))]
    )


def _hidden_sql(sql: str, dialect: str, select: bool):
    """`(reason, detail)` when `sql` holds text its database would run and sqlglot would not parse as a statement of
    its own, else None.

    A comment form of `_ambiguous_comment` is refused, with the form's name as the reason, inside a string literal
    or a quoted name too.

    In the MySQL family, a backslash before a quote is refused, in the raw text. MySQL's `NO_BACKSLASH_ESCAPES` mode
    ends a literal where sqlglot does not: after a backslash, sqlglot reads a quote as part of the literal and MySQL
    in that mode reads it as the literal's end, so everything after it may be SQL the parser took for text.

    A `U&"..."` identifier is refused in every dialect. Postgres reads its escapes, so `U&"pg_\\0073leep"` names
    `pg_sleep`, and sqlglot keeps them, so the function checks above never see the name. It is looked for in the raw
    text.

    The T-SQL statement words are looked for only when `select` says the statement is a SELECT, since a write
    statement starts with one.
    """
    comment = _ambiguous_comment(sql, dialect, in_quotes=True)
    if comment is not None:
        return (comment, None)
    if re.search(r"(?<![\w\$])[uU]&\"", sql) is not None:
        return ("unicode-identifier", None)
    if dialect == "tsql" and select:
        quoted = (sqlglot.TokenType.STRING, sqlglot.TokenType.NATIONAL_STRING, sqlglot.TokenType.IDENTIFIER)
        for tok in sqlglot.tokenize(sql, read=dialect):
            if tok.token_type in quoted:
                continue
            # sqlglot keeps a character such as U+200B inside a word, `t<U+200B>EXEC`, where SQL Server may end the
            # word. Each piece between characters that cannot be part of a name is checked on its own.
            for word in re.split(r"[^\w@#$]+", tok.text):
                if word.upper() in _TSQL_STATEMENT_WORDS:
                    return ("statement-word", word.upper())
    if dialect in _MYSQL_FAMILY_DIALECTS and re.search(r"\\['\"`]", sql) is not None:
        return ("backslash-quote", None)
    return None


# A Postgres name: it may hold `$` and digits after its first character, so `a$q$` is one name, not a dollar quote.
_PG_WORD = re.compile(r"[A-Za-z_\x80-\U0010ffff][A-Za-z_0-9$\x80-\U0010ffff]*")
_PG_DOLLAR_QUOTE = re.compile(r"\$(?:[A-Za-z_\x80-\U0010ffff][A-Za-z_0-9\x80-\U0010ffff]*)?\$")
_LINE_END = re.compile(r"[\n\r]")
# The characters Postgres reads as whitespace, and `\v`, which it refuses outside a literal or a comment. It reads any
# other character from U+0080 up as part of a name.
_PG_SPACE = frozenset(" \t\n\r\f\v")


def _pg_quoted_end(sql: str, i: int, quote: str, backslash_escapes: bool):
    """The index after the `quote` that ends the literal or quoted name whose text starts at `i`, a doubled `quote`
    standing for one, or None when it does not end."""
    n = len(sql)
    while i < n:
        c = sql[i]
        if c == "\\" and backslash_escapes:
            i += 2
        elif c == quote:
            if sql.startswith(quote * 2, i):
                i += 2
            else:
                return i + 1
        else:
            i += 1
    return None


def _pg_token_end(sql: str, i: int):
    """The index at which to resume scanning after index `i` of `sql`, as Postgres reads it with
    `standard_conforming_strings` on, its default: the end of the word, literal, quoted name or dollar quote that
    starts at `i`, else `i + 1`. The character at `i` is not whitespace, `;` or the start of a comment. None when a
    literal, quoted name or dollar quote starting at `i` does not end."""
    word = _PG_WORD.match(sql, i)
    if word is not None:
        prefix, end = word.group().lower(), word.end()
        if not sql.startswith("'", end) and not (prefix == "u" and sql.startswith("&'", end)):
            return end
        # E'' reads backslash escapes whatever the setting; B'', X'' and U&'' read none. N'' is an ordinary
        # literal after its prefix.
        if prefix == "e":
            return _pg_quoted_end(sql, end + 1, "'", True)
        if prefix in ("b", "x"):
            return _pg_quoted_end(sql, end + 1, "'", False)
        if prefix == "u":
            return _pg_quoted_end(sql, end + 2, "'", False)
        return _pg_quoted_end(sql, end + 1, "'", False)
    if sql[i] == "'":
        return _pg_quoted_end(sql, i + 1, "'", False)
    if sql[i] == '"':
        return _pg_quoted_end(sql, i + 1, '"', False)
    dollar = _PG_DOLLAR_QUOTE.match(sql, i)
    if dollar is not None:
        close = sql.find(dollar.group(), dollar.end())
        return None if close == -1 else close + len(dollar.group())
    # Any other character is one token here. A digit before a letter lets the letter start a word, so `1e'...'`
    # reads as `1` and an E'' literal, as Postgres before 15 reads it; Postgres 15 and later refuse it.
    return i + 1


def _pg_line_comment_end(sql: str, i: int) -> int:
    """The index after the line end that ends the `--` comment at `i` of `sql`, or the length of `sql`."""
    match = _LINE_END.search(sql, i)
    return len(sql) if match is None else match.end()


def _pg_block_comment(sql: str, i: int):
    """`(end, nested)` of the `/*` comment at `i` of `sql`, comments nesting as Postgres nests them: the index after
    the `*/` that ends it, or the length of `sql`, and whether it holds a `/*`."""
    depth, nested, i, n = 1, False, i + 2, len(sql)
    while i < n and depth:
        if sql.startswith("/*", i):
            depth, nested, i = depth + 1, True, i + 2
        elif sql.startswith("*/", i):
            depth, i = depth - 1, i + 2
        else:
            i += 1
    return i, nested


def _postgres_statement_count(sql: str) -> int:
    """The number of statements Postgres reads in `sql` with `standard_conforming_strings` on, its default, counting a
    piece between semicolons only when it holds more than whitespace and comments. A literal or quoted name that does
    not end ends the count, and its piece counts; a comment that does not end runs to the end of `sql`."""
    count, content, i, n = 0, False, 0, len(sql)
    while i < n:
        c = sql[i]
        if c == ";":
            count, content, i = count + content, False, i + 1
        elif c in _PG_SPACE:
            i += 1
        elif sql.startswith("--", i):
            i = _pg_line_comment_end(sql, i)
        elif sql.startswith("/*", i):
            i, _ = _pg_block_comment(sql, i)
        else:
            content = True
            i = _pg_token_end(sql, i)
            if i is None:
                break
    return count + content


def _postgres_nested_comment(sql: str) -> bool:
    """Whether Postgres, with `standard_conforming_strings` on, its default, reads in `sql` a `/* ... */` comment that
    holds a `/*`. The text after a literal or quoted name that does not end is not read."""
    i, n = 0, len(sql)
    while i < n:
        if sql.startswith("--", i):
            i = _pg_line_comment_end(sql, i)
        elif sql.startswith("/*", i):
            i, nested = _pg_block_comment(sql, i)
            if nested:
                return True
        elif sql[i] == ";" or sql[i] in _PG_SPACE:
            i += 1
        else:
            i = _pg_token_end(sql, i)
            if i is None:
                return False
    return False


def _unbracketed(stmt: exp.Expression) -> exp.Expression:
    """`stmt` without the brackets around the whole query: `(SELECT 1)` parses as a subquery with no alias."""
    while isinstance(stmt, exp.Subquery) and not stmt.alias:
        stmt = stmt.this
    return stmt


def _statement_reason(stmt: exp.Expression, sql: str, dialect: str):
    """`(reason, detail)` for why `stmt`, parsed from `sql`, fails the checks every statement type shares, else None."""
    function = _session_effect_function(stmt, dialect)
    if function is not None:
        return ("session-function", function)
    if _external_table(stmt, dialect):
        return ("external-table", None)
    executor = _sql_executing_function(stmt)
    if executor is not None:
        return ("sql-executing-function", executor)
    if _dynamic_function_call(stmt):
        return ("dynamic-function-call", None)
    return _hidden_sql(sql, dialect, isinstance(_unbracketed(stmt), (exp.Select, exp.SetOperation)))


def _not_read_only_reason(stmts, sql: str, dialect: str):
    """`(reason, detail)` for why `stmts`, parsed from `sql`, are not one read-only SELECT, else None."""
    if not stmts:
        return ("not-a-select", None)
    if len(stmts) != 1:
        return ("multiple-statements", None)
    if not isinstance(_unbracketed(stmts[0]), (exp.Select, exp.SetOperation)):
        return ("not-a-select", None)
    if not _read_only(stmts[0]):
        return ("writes-or-locks", None)
    return _statement_reason(stmts[0], sql, dialect)


def _rebuild_problem(sql: str, rebuilt: str, stmt_type: str, dialect: str):
    """`(reason, detail)` for why `rebuilt`, SQLGlot's reconstruction of the statement `sql` of `stmt_type`, fails the
    checks of a rebuild, else None."""
    # The checks of `sql` read `sql`, and the caller runs `rebuilt`. SQLGlot's writer does not always produce text that
    # reads back as the tree it wrote: an E'' string holding `\\` comes back with one backslash, so its quote moves,
    # and a dollar-quoted alias comes back bare.
    # A rebuild equal to `sql` reads as `sql` did, so it is not parsed again.
    if rebuilt != sql:
        again = json.loads(is_single_stmt_of_type(rebuilt, stmt_type, dialect))
        if not again.get("allowed_stmt_type?"):
            return ("rebuild-differs", again.get("reason"))
    if dialect == "postgres" and _postgres_statement_count(rebuilt) > 1:
        return ("rebuild-differs", "multiple-statements")
    return None


def is_single_stmt_of_type(sql: str, stmt_type: str = "read", dialect: str = None, check_rebuild: bool = False) -> str:
    """Validates that a query is a single read statement (SELECT) or a single write statement (INSERT, UPDATE, DELETE)
    and returns the query reconstructed from the parsed AST.

    Every mode applies the checks the statement types share.
    `stmt_type` "read-only" is stricter than "read": the SELECT must also hold nothing that writes or locks anywhere in
    its tree, and statements holding only a comment after the last semicolon are not counted. When the statement is
    refused for what it holds, `reason` says why, with `reason_detail` for the reasons that have one.

    With `check_rebuild`, the reconstruction of a statement of the allowed type must also pass the same checks (reason
    "rebuild-differs", with the reconstruction's own reason, when it has one, as `reason_detail`), and for "postgres",
    Postgres must read it as one statement with `standard_conforming_strings` on, its default (reason
    "rebuild-differs", detail "multiple-statements").
    """
    result = {"is_single_stmt?": False, "allowed_stmt_type?": False}
    try:
        stmts = sqlglot.parse(_split_placeholder_casts(sql, dialect), read=dialect)
        allowed_types = (exp.Select, exp.SetOperation)
        if stmt_type == "read-only":
            stmts = _nonempty_statements(stmts)
        elif stmt_type != "read":
            allowed_types = (exp.Update, exp.Insert, exp.Delete)
        if stmt_type == "read-only":
            problem = _not_read_only_reason(stmts, sql, dialect)
        elif len(stmts) == 1:
            problem = _statement_reason(stmts[0], sql, dialect)
        else:
            problem = None
        rebuilt = None
        if len(stmts) == 1:
            rebuilt = stmts[0].sql(dialect=dialect) if dialect else stmts[0].sql()
            allowed = isinstance(_unbracketed(stmts[0]), allowed_types)
            if problem is None and check_rebuild and allowed:
                problem = _rebuild_problem(sql, rebuilt, stmt_type, dialect)
        if problem is not None:
            result["reason"], result["reason_detail"] = problem
        if rebuilt is not None:
            result["is_single_stmt?"] = True
            if allowed and problem is None:
                result["allowed_stmt_type?"] = True
            result["sql"] = rebuilt
    except Exception as e:
        result["error"] = str(e)
    if stmt_type == "read-only" and "error" in result:
        result["reason"] = "unparseable"
    return json.dumps(result)
