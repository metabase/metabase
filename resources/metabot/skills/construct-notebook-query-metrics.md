---
id: construct-notebook-query-metrics
title: Construct notebook query — metrics, measures, segments and saved questions
description: Using a defined metric, measure or segment, or a saved question or model (source-card), in construct_notebook_query. Load when you have found one and build on it.
tools: [construct_notebook_query, document_construct_model_chart]
priority: 50
---
# Construct Query Reference — Metrics, measures, segments and saved questions

The base clause shape, field references, and rules live in the **construct-notebook-query-core** skill; joins, stages and custom columns live in **construct-notebook-query-joins**; the operator/function catalogs live in **construct-notebook-query-operators**.

## Saved questions and models (`source-card`)

Instead of `source-table`, use `source-card` to query an existing question or model. The value is the card's **portable entity id** — a 21-char opaque string reported by search and `read_resource` as `portable_entity_id`.

1. Get the `portable_entity_id` from a tool response. `search` and `read_resource` (`metabase://question/<id>`, `metabase://model/<id>`) include it on the result tag — reuse what's already in context, no extra call needed.
2. Copy it **verbatim** into `source-card`. The id is opaque — never guess, construct, or abbreviate.
3. Reference the card's columns by their output **name** (a string in slot 3), not by portable FK. If you don't know the names and `read_resource` is available, call `read_resource metabase://question/<numeric-id>/fields` (or `.../model/...`). If `read_resource` is unavailable, use `list_available_fields` with the card's numeric ID in `model_ids` and `[]` in the required `table_ids` and `metric_ids`. For a **saved question**, the tool returns a `<metabase_question>` block with the question's fields and, when available, its saved query. Reuse column names from an earlier `search` or tool result rather than guessing.

```json
{"lib/type": "mbql.stage/mbql",
 "source-card": "T4wA_GPFwGb6R4FxIDGTo",
 "filters": [[">", {}, ["field", {}, "total"], 100]],
 "limit": 50}
```

A stage has either `source-table` **or** `source-card`, never both. The card must live in the same database as the rest of the query (no cross-database queries). Falling back to native SQL like `SELECT * FROM {{#<id>-<slug>}}` is **not** acceptable — always use `source-card`.

## Metrics

> Before hand-building any named aggregation (a rate, ratio, or "X rate"/"average X"), check whether a published **metric** or table **measure** already defines it and reference that instead. Build it yourself only when discovery finds no matching definition: the **construct-notebook-query-core** skill has the ratio example.

A metric is a predefined aggregation. Its `<metric>` tag identifies the source to use: a base table, saved question or model. Build the stage on that source. The tag carries at most one of these attributes:

- `base_table_fully_qualified_name` names a base table. Combine it with `database_name` to form the portable FK for `source-table`.
- `source_card_portable_entity_id` names a saved question or model. Copy the ID verbatim into `source-card`.
- `source_unavailable="true"` means that the metric has no source available to you. Do not use it.

To use a metric:

1. Copy the source attribute into the stage. Never invent schema or table names, or substitute a base table for the source card. If the tag carries `source_unavailable="true"`, or carries neither source attribute, do not use the metric or guess its source. Say that the metric is not available to you and express the aggregation directly instead, or ask which source to use.
2. Reference the metric as `["metric", {}, "<portable_entity_id>"]` in `aggregation`.
3. Use dimensions from the metric's **Dimensions** table for filters and breakouts on the same stage. Read the `Source table` column first. Names such as `id` and `created_at` can appear on several tables, and the table determines how to reference a dimension:
   - Copy `Reference` verbatim for a dimension on the metric's own source. Its portable FK works on card and table stages.
   - A renamed copy of a joined column, with an output name such as `NAME_2`, has no portable FK. Its `Reference` is that output name as a string. Copy it as given.
   - A `Reference` that starts with `["field"` is a full field clause. Copy it as is. A table that a card reaches through two FK columns gets such a clause in each of its rows, for example `PUBLIC.CATEGORIES (via Peer → Category)`.
   - A dimension on an FK-related table can be used in `breakout:` when one foreign key reaches that table. This works on a `source-table` and a `source-card` stage alike. Otherwise, if its `Reference` is not a full field clause, follow the tool's error. Add an explicit `joins` entry (see the **construct-notebook-query-joins** skill) on the same stage. Keep the metric's source, and break out on the field with the join alias.
   - Use the output machine name for an expression or aggregation column computed by the card. These columns have no portable FK.

A table metric with `base_table_fully_qualified_name="PUBLIC.ORDERS"`:

```json
{"lib/type": "mbql.stage/mbql",
 "source-table": ["Sample Database", null, "ORDERS"],
 "filters": [[">", {}, ["field", {},
                        ["Sample Database", null, "ORDERS", "TOTAL"]], 0]],
 "aggregation": [["metric", {}, "aB3cD4eF5gH6iJ7kL8mN9"]]}
```

A card metric with `source_card_portable_entity_id="T4wA_GPFwGb6R4FxIDGTo"`:

```json
{"lib/type": "mbql.stage/mbql",
 "source-card": "T4wA_GPFwGb6R4FxIDGTo",
 "filters": [[">", {}, ["field", {},
                        ["Sample Database", null, "ORDERS", "TOTAL"]], 0]],
 "aggregation": [["metric", {}, "aB3cD4eF5gH6iJ7kL8mN9"]]}
```

A metric with `source_card_portable_entity_id` requires that exact card. Substituting its base table causes an `Incompatible metric` error. Some metrics whose definition starts from a card require a base table instead; their tags carry `base_table_fully_qualified_name`. Use the attribute provided by the tag.

Metrics are aggregations. Put the metric's own `portable_entity_id` in its `aggregation` clause, never in `source-table` or `source-card`. The `source_card_portable_entity_id` identifies its source card and belongs in `source-card`. Use `metabase://metric/<id>` URIs to read metadata via `read_resource`; do not embed them in queries.

## Using measures and segments

A measure or segment can be referenced two ways. **Prefer the opaque-id clause** — it preserves the measure/segment's identity in the rendered notebook (chip with the official name, click-through to the definition, lineage tooling sees the dependency, definition updates propagate).

### Preferred — opaque-id clause

Each `<measure>` and `<segment>` block on a `<table>` carries a `portable_entity_id="…"` attribute (a 21-char NanoID). Copy it verbatim:

```json
"aggregation": [["measure", {}, "<portable_entity_id>"]]
"filters": [["segment", {}, "<portable_entity_id>"]]
```

The stage's `source-table` must be the table the measure/segment belongs to (the same `<table>` block where you saw the `<measure>` / `<segment>` element).

### Fallback — inline the `<definition>` body

When you need to **compose on top of** a measure or segment (add an extra filter the segment doesn't include, breakout an aggregation the measure doesn't have, …), copy the JSON array inside `<definition>` directly into your stage's `aggregation: [...]` (measure) or `filters: [...]` (segment) and add your own clauses alongside. The definition is in the same portable form the tool expects.

### Don't

- Never invent a `portable_entity_id` — only use the value reported in a tool response.
- The matching aggregation-only opaque-id clause is `["metric", {}, "<portable_entity_id>"]` (for metrics, which live independently of a table — see Metrics above).
