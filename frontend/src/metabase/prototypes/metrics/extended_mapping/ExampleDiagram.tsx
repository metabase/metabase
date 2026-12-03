import { render as renderDiagram } from "pele";
import { useMemo } from "react";

import { Box, Stack, Text } from "metabase/ui";

import { dimensionLabelOf } from "../explorer_v3/dimensions";
import type { MetricExample } from "../explorer_v3/examples";
import { SEGMENTS } from "../explorer_v3/segments";

import S from "./ExampleDiagram.module.css";
import { ALL_COLUMNS, SAVED_METRICS, TABLES } from "./catalog";

// Adapted from explorer_v2/ExampleDiagram.tsx, which reads Iteration 2's catalog.

const FONT_SIZE = 13;

type TableLink = { from: string; to: string; key: string };

/** The foreign keys the catalog's columns are reached through. */
const TABLE_LINKS = ALL_COLUMNS.reduce<TableLink[]>((links, column) => {
  if (column.via == null) {
    return links;
  }
  const to = column.field.slice(0, column.field.indexOf("."));
  const isKnown = links.some(
    (link) => link.from === column.table && link.to === to,
  );
  return isKnown
    ? links
    : [...links, { from: column.table, to, key: `${column.via} ID` }];
}, []);

type Graph = { lines: string[]; tables: string[] };

const quote = (label: string) => `"${label.replace(/"/g, "#quot;")}"`;

/** A name as a node id: "Analytic Events" has a space. */
const slug = (name: string) => name.replace(/\W+/g, "_");

const tableId = (table: string) => `table_${slug(table)}`;

const joinId = ({ from, to }: TableLink) => `join_${slug(from)}_${slug(to)}`;

type FilterTarget = {
  /** The node the filters point at. */
  target: string;
  /** The tables that node reads. */
  tables: string[];
};

/** The columns a filter reads on these tables, like "People.Source". */
const filterFields = ({
  filter,
  tables,
}: {
  filter: string;
  tables: string[];
}) => {
  const label = dimensionLabelOf(filter);
  return [
    ...new Set(
      ALL_COLUMNS.filter(
        (column) => column.label === label && tables.includes(column.table),
      ).map((column) => column.field),
    ),
  ];
};

/** The segment's name when the filter is one, then the columns behind it. */
const filterNodeLabel = ({
  filter,
  tables,
}: {
  filter: string;
  tables: string[];
}) => {
  const segment = SEGMENTS.find(
    ({ table, conditions }) =>
      tables.includes(table) &&
      conditions.length === 1 &&
      conditions[0] === filter,
  );
  const label = dimensionLabelOf(filter);
  const [field] = filterFields({ filter, tables });
  if (segment == null) {
    return [filter, ...filterFields({ filter, tables })].join("<br/>");
  }
  const definition =
    label != null && field !== undefined
      ? filter.replace(label, field)
      : filter;
  return `${segment.name}<br/>${definition}`;
};

const filterLines = ({
  filters,
  target,
  tables,
}: FilterTarget & { filters: string[] }) =>
  filters.map(
    (filter, index) =>
      `${target}_filter${index}{{${quote(filterNodeLabel({ filter, tables }))}}}:::filter -.-> ${target}`,
  );

/** The metric as a node, with what feeds it: measures, or metrics used as terms. */
function metricGraph({
  example,
  id,
}: {
  example: MetricExample;
  id: string;
}): Graph {
  const measureGraph = ({
    measure,
    filters,
    pillId,
  }: {
    measure: string;
    filters: string[];
    pillId: string;
  }): Graph => {
    const table = TABLES[measure];
    if (table === undefined) {
      return { lines: [], tables: [] };
    }
    // Unfiltered, it's the same measure wherever it's used: one node.
    const nodeId = filters.length > 0 ? pillId : `measure_${slug(measure)}`;
    return {
      lines: [
        `${tableId(table)} --> ${nodeId}[${quote(measure)}]:::measure`,
        `${nodeId} --> ${id}`,
        ...filterLines({ filters, target: nodeId, tables: [table] }),
      ],
      tables: [table],
    };
  };

  const pills = example.formula.flatMap((part, index): Graph[] => {
    const pillId = `${id}_${index}`;
    if (typeof part === "string") {
      return part in TABLES
        ? [measureGraph({ measure: part, filters: [], pillId })]
        : [];
    }
    if ("measure" in part) {
      return [measureGraph({ ...part, pillId })];
    }
    const inner = SAVED_METRICS.find(
      (candidate) => candidate.id === part.metric,
    );
    if (inner == null) {
      return [];
    }
    const innerGraph = metricGraph({ example: inner, id: pillId });
    return [
      {
        lines: [
          ...innerGraph.lines,
          `${pillId} --> ${id}`,
          ...filterLines({
            filters: part.filters,
            target: pillId,
            tables: innerGraph.tables,
          }),
        ],
        tables: innerGraph.tables,
      },
    ];
  });

  const tables = pills.flatMap((pill) => pill.tables);
  return {
    lines: [
      `${id}([${quote(example.name)}]):::metric`,
      ...pills.flatMap((pill) => pill.lines),
      ...filterLines({ filters: example.where, target: id, tables }),
    ],
    tables,
  };
}

/**
 * Mermaid for the example: tables, the measures on them, and the metrics.
 * What joins two tables sits to their left on plain lines, so the tables line
 * up: an arrow between them would read as one measure depending on the other.
 */
function diagramSource(example: MetricExample): string {
  const graph = metricGraph({ example, id: "metric" });
  const tables = [...new Set(graph.tables)];
  const links = TABLE_LINKS.filter(({ from }) => tables.includes(from));
  const directLinks = links.filter(({ to }) => tables.includes(to));
  // Tables no measure is on, reached through a key: dimensions come from them.
  const lookupLinks = links.filter(({ to }) => !tables.includes(to));
  const lookupTables = [...new Set(lookupLinks.map(({ to }) => to))];
  // A table with no join would sit a column left of the joined ones: an
  // invisible line from that column keeps the measures' tables lined up.
  const leftmost = [
    ...lookupTables.map(tableId),
    ...directLinks.map(joinId),
  ].at(0);
  const unjoinedTables = tables.filter(
    (table) => !links.some(({ from, to }) => from === table || to === table),
  );

  return [
    "flowchart LR",
    ...lookupTables.map(
      (table) => `${tableId(table)}[(${quote(table)})]:::lookup`,
    ),
    ...tables.map((table) => `${tableId(table)}[(${quote(table)})]:::table`),
    ...lookupLinks.map(
      ({ from, to, key }) =>
        `${tableId(to)} ---|${quote(key)}| ${tableId(from)}`,
    ),
    ...directLinks.flatMap((link) => [
      `${joinId(link)}(${quote(`${link.from}.${link.key} → ${link.to}`)}):::join --- ${tableId(link.from)}`,
      `${joinId(link)} --- ${tableId(link.to)}`,
    ]),
    ...(leftmost === undefined
      ? []
      : unjoinedTables.map((table) => `${leftmost} ~~~ ${tableId(table)}`)),
    // A measure two metrics share is drawn, and fed by its table, once.
    ...new Set(graph.lines),
  ].join("\n");
}

/** How the loaded example's tables, measures, metrics and filters relate. */
export function ExampleDiagram({ example }: { example: MetricExample }) {
  const svg = useMemo(
    () =>
      renderDiagram(diagramSource(example), {
        fontFamily: "Lato, sans-serif",
        fontSize: FONT_SIZE,
      }).svg,
    [example],
  );

  return (
    <Stack gap="md" w="100%">
      <Text c="text-secondary">
        Tables feed measures, measures feed metrics. Plain lines are how the
        tables join, dashed arrows are filters.
      </Text>
      <Box
        className={S.diagram}
        // Built from our own catalog, not user input.
        dangerouslySetInnerHTML={{ __html: svg }}
      />
    </Stack>
  );
}
