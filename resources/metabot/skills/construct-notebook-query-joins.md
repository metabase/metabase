---
id: construct-notebook-query-joins
title: Construct notebook query — joins, stages and custom columns
description: Explicit joins, several query stages, and custom columns (expressions) in construct_notebook_query. Load when you need one that core does not cover.
tools: [construct_notebook_query, document_construct_model_chart]
priority: 50
---
# Construct Query Reference — Joins, stages and custom columns

The base clause shape, field references, and rules live in the **construct-notebook-query-core** skill; metrics, measures, segments and `source-card` live in **construct-notebook-query-metrics**; the operator/function catalogs live in **construct-notebook-query-operators**.

## Expressions

Define custom columns inside a stage using `expressions` and reference by name with `["expression", {}, "<Name>"]`. Object form (preferred); the name becomes the column's display name.

```json
"expressions": {
  "Subtotal": ["+", {},
               ["field", {}, ["Sample Database", null, "ORDERS", "TOTAL"]],
               ["field", {}, ["Sample Database", null, "ORDERS", "TAX"]]]
},
"aggregation": [["sum", {}, ["expression", {}, "Subtotal"]]]
```

A sequential form is also accepted, but the name must live in the defining clause's own options as `lib/expression-name` — `[["+", {"lib/expression-name": "Subtotal"}, <a>, <b>], ...]`. There is no `["expression", {}, "Name", expr]` definition form; `["expression", {}, "<Name>"]` is only a *reference* to an already-defined expression. Prefer the object form above.

## Joins (explicit)

```json
"joins": [{
  "alias": "Products",
  "strategy": "left-join",
  "stages": [{"lib/type": "mbql.stage/mbql",
              "source-table": ["Sample Database", null, "PRODUCTS"]}],
  "conditions": [["=", {},
    ["field", {}, ["Sample Database", null, "ORDERS", "PRODUCT_ID"]],
    ["field", {"join-alias": "Products"},
     ["Sample Database", null, "PRODUCTS", "ID"]]]]
}],
"breakout": [["field", {"join-alias": "Products"},
              ["Sample Database", null, "PRODUCTS", "CATEGORY"]]]
```

- `alias` is a free-choice string; use it consistently in conditions, breakout, aggregation, order-by.
- `strategy` is one of `"left-join"`, `"right-join"`, `"inner-join"`, `"full-join"`. Default `"left-join"`.
- **Every** field reference on the joined side must carry `{"join-alias": "<same-alias>"}`.
- Join `conditions` accept only `=`, `!=`, `<`, `<=`, `>`, `>=` — no `between`, `in`, `and`/`or` wrappers.

## Implicit joins

Reference a field on a related table directly — when the source has exactly one FK to that target, the tool auto-fills `source-field` and performs the implicit join:

```json
"source-table": ["Sample Database", null, "ORDERS"],
"aggregation": [["count", {}]],
"breakout": [["field", {}, ["Sample Database", null, "PRODUCTS", "CATEGORY"]]]
```

- If the error says the field is reachable through several foreign keys, list the source table's fields and retry with explicit `{"source-field": ["DB", "SCH", "SRC", "FK_COL"]}` on the field to select the intended FK.
- **No FK path** → `:no-fk-path`. Switch to an explicit `joins` entry, or pick a field on the source table.
- Inside an explicit `joins` block, joined-side field refs still need `{"join-alias": ...}` — implicit-join repair does not rewrite those.
- If the FK column lives on a previous stage's output, write `{"source-field-name": "<col>"}` (not auto-filled).
- If multiple explicit joins all expose the target FK, `:ambiguous-fk-via-join` lists them — set `{"source-field-join-alias": "<alias>"}` to pick one.

**Tip:** where `read_resource` is available, discover FKs with `read_resource metabase://table/<id>/fields` — FK columns are tagged `fk_target_fully_qualified_name="schema.table.field"`, so always look for one before assuming a column lives on the current table. In the field lines of a related table, the target follows `->` instead. Without `read_resource`, call `list_available_fields` with the table's id in `table_ids` — it emits the same `fk_target_fully_qualified_name` on every FK column. (All three id arrays — `table_ids`, `model_ids`, `metric_ids` — are required; pass `[]` for the ones you don't need.)

## Multi-stage queries

Every stage after the first consumes the previous stage's output. Only the first stage has a `source-table`/`source-card`; later stages omit it.

Post-aggregation filter — count orders per product, keep only those with > 10:

```json
"stages": [
  {"lib/type": "mbql.stage/mbql",
   "source-table": ["Sample Database", null, "ORDERS"],
   "aggregation": [["count", {}]],
   "breakout": [["field", {}, ["Sample Database", null, "ORDERS", "PRODUCT_ID"]]]},
  {"lib/type": "mbql.stage/mbql",
   "filters": [[">", {}, ["field", {}, "count"], 10]]}
]
```

Re-aggregate — average daily total by month:

```json
"stages": [
  {"lib/type": "mbql.stage/mbql",
   "source-table": ["Sample Database", null, "ORDERS"],
   "aggregation": [["sum", {}, ["field", {}, ["Sample Database", null, "ORDERS", "TOTAL"]]]],
   "breakout": [["field", {"temporal-unit": "day"},
                 ["Sample Database", null, "ORDERS", "CREATED_AT"]]]},
  {"lib/type": "mbql.stage/mbql",
   "aggregation": [["avg", {}, ["field", {}, "sum"]]],
   "breakout": [["field", {"temporal-unit": "month"}, ["field", {}, "CREATED_AT"]]]}
]
```

- Cross-stage refs use a **string name** in slot 3 (e.g. `["field", {}, "count"]`). The name is whatever the previous stage's aggregation/breakout/field produced (`count`, `sum`, or the source field's name). A `distinct` (count-of-distinct-values) aggregation produces a column named **`count`** — reference it as `["field", {}, "count"]`, not `"distinct"`.
- Within the **same stage**, refer to your own aggregation with `["aggregation", {}, <idx>]` (see the **construct-notebook-query-core** skill). In a **later** stage, use the cross-stage string-name form against the previous stage's output.
- Joins, expressions, filters, aggregation, breakout, order-by, limit are all valid in later stages.

## Rates and ratios (numerator ÷ denominator)

A rate like **open rate**, **bounce rate**, **conversion rate**, or **% of total** divides one aggregation by another. What you **cannot** do is divide two aggregations inside `expressions:` — a custom column is computed per row, so aggregations aren't allowed there and you get a *non-aggregation expression* error. When the ratio is all you need, divide inside `aggregation:` in one stage: the **construct-notebook-query-core** skill has the example.

**Two stages** — use this when you also want the numerator and denominator as their own columns, or when the ratio needs further post-aggregation work. Compute them as separate aggregations in **stage 1**, then divide in **stage 2**.

Worked example — share of small orders per month (`count of orders under $50 ÷ total orders`):

```json
{"lib/type": "mbql/query",
 "stages": [
   {"lib/type": "mbql.stage/mbql",
    "source-table": ["Sample Database", null, "ORDERS"],
    "aggregation": [
      ["count-where", {}, ["<", {}, ["field", {}, ["Sample Database", null, "ORDERS", "TOTAL"]], 50]],
      ["count", {}]],
    "breakout": [["field", {"temporal-unit": "month"},
                  ["Sample Database", null, "ORDERS", "CREATED_AT"]]]},
   {"lib/type": "mbql.stage/mbql",
    "expressions": {
      "Small Order Rate": ["/", {}, ["field", {}, "count_where"], ["field", {}, "count"]]},
    "fields": [["field", {}, "CREATED_AT"],
               ["expression", {}, "Small Order Rate"]]}]}
```

Stage 2 references each stage-1 aggregation by the **output column name** it produced — `count`, `sum`, `avg`, etc., and `count_where` for `count-where` — and a `breakout`/passthrough column keeps its own name (e.g. `CREATED_AT`). Don't worry about the exact spelling: the tool canonicalises common variants for you (a hyphenated `count-where` or a quoted `"count"` is matched to the real column), so use the natural name. If two aggregations would collide on a name, give one an explicit `{"name": "..."}` to disambiguate. Multiply by 100 for a percentage: `["*", {}, ["/", {}, ["field", {}, "count_where"], ["field", {}, "count"]], 100]`.
