import { useMemo } from "react";
import { msgid, ngettext, t } from "ttag";

import { Link } from "metabase/common/components/Link";
import { ErrorSection } from "metabase/transforms/components/ErrorSection";
import type { TreeTableColumnDef } from "metabase/ui";
import {
  Anchor,
  Badge,
  Box,
  Card,
  Divider,
  Ellipsified,
  Group,
  Icon,
  Stack,
  Text,
  Title,
  TreeTable,
  useTreeTableInstance,
} from "metabase/ui";
import type {
  DataTestResultColumn,
  DataTestRow,
  DataTestRunStoredResult,
  TransformTestExpectationResult,
} from "metabase-types/api";

import {
  formatDataTestRunStatus,
  getExpectationAnchor,
  isFailedDataTestRunStatus,
} from "../../utils";

type DataTestRunResultProps = {
  result: DataTestRunStoredResult;
  testUrl: string;
};

export function DataTestRunResult({ result, testUrl }: DataTestRunResultProps) {
  return (
    <Stack component="section" aria-label={t`Result`} gap="lg">
      <Title order={4}>{t`Result`}</Title>
      {"expectations" in result ? (
        result.expectations.map((expectation) => (
          <ExpectationResult
            key={expectation.name}
            expectation={expectation}
            testUrl={testUrl}
          />
        ))
      ) : (
        <ErrorSection run={result} showTitle={false} />
      )}
    </Stack>
  );
}

type ExpectationResultProps = {
  expectation: TransformTestExpectationResult;
  testUrl: string;
};

function ExpectationResult({ expectation, testUrl }: ExpectationResultProps) {
  const { name, status, error, columns = [], truncated = 0 } = expectation;
  const rows = useMemo(() => getDiffRows(expectation), [expectation]);
  const rowCountLabel = getRowCountLabel(expectation);
  const mismatchLabel = getMismatchLabel(expectation);

  return (
    <Card withBorder p={0} role="group" aria-label={name}>
      <Group gap="sm" px="lg" py="md" wrap="nowrap">
        <Icon name="list" c="core-brand" />
        <Anchor
          component={Link}
          to={`${testUrl}#${getExpectationAnchor(name)}`}
          fw="bold"
        >
          {name}
        </Anchor>
        <Group gap="md" ml="auto" flex="none" wrap="nowrap">
          {status === "failed" && rowCountLabel != null && (
            <Text c="text-secondary">{rowCountLabel}</Text>
          )}
          <Badge
            variant="light"
            color={isFailedDataTestRunStatus(status) ? "negative" : "positive"}
            size="sm"
            flex="none"
          >
            {formatDataTestRunStatus(status)}
          </Badge>
        </Group>
      </Group>
      {error != null && (
        <Box px="lg" pb="lg">
          <ErrorSection run={error} showTitle={false} />
        </Box>
      )}
      {mismatchLabel != null && (
        <Text c="text-secondary" px="lg" pb="md">
          {mismatchLabel}
        </Text>
      )}
      {rows.length > 0 && (
        <>
          <Divider />
          <DiffTable name={name} columns={columns} rows={rows} />
        </>
      )}
      {truncated > 0 && (
        <>
          <Divider />
          <Text c="text-secondary" px="lg" py="md">
            {rows.length > 0
              ? t`Some rows are not shown.`
              : t`The rows were too large to store.`}
          </Text>
        </>
      )}
    </Card>
  );
}

type DiffRowKind = "unexpected" | "missing";

type DiffRow = {
  id: string;
  kind: DiffRowKind;
  row: DataTestRow;
};

function getDiffRows(expectation: TransformTestExpectationResult): DiffRow[] {
  const unexpected =
    expectation.type === "empty"
      ? (expectation.sample ?? [])
      : (expectation["extra-rows"] ?? []);
  const missing =
    expectation.type === "empty" ? [] : (expectation["missing-rows"] ?? []);

  return [
    ...unexpected.map((row, index) => ({
      id: `unexpected-${index}`,
      kind: "unexpected" as const,
      row,
    })),
    ...missing.map((row, index) => ({
      id: `missing-${index}`,
      kind: "missing" as const,
      row,
    })),
  ];
}

function getRowCountLabel(expectation: TransformTestExpectationResult) {
  if (expectation.type === "empty") {
    return t`Expected no rows`;
  }
  const rowCounts = expectation["row-counts"];
  if (rowCounts == null) {
    return null;
  }
  const { actual, expected } = rowCounts;
  const returnedLabel = ngettext(
    msgid`Returned ${actual} row`,
    `Returned ${actual} rows`,
    actual,
  );
  return t`${returnedLabel}, expected ${expected}`;
}

function getMismatchLabel(expectation: TransformTestExpectationResult) {
  if (expectation.type === "empty" || !expectation["cell-mismatches"]?.length) {
    return null;
  }
  const columnNames = expectation["cell-mismatches"]
    .map((mismatch) => mismatch.column)
    .join(", ");
  return t`Columns that differ: ${columnNames}`;
}

function getKindLabel(kind: DiffRowKind) {
  return kind === "unexpected" ? t`Unexpected` : t`Missing`;
}

type DiffTableProps = {
  name: string;
  columns: DataTestResultColumn[];
  rows: DiffRow[];
};

function DiffTable({ name, columns, rows }: DiffTableProps) {
  const tableColumns = useMemo(
    (): TreeTableColumnDef<DiffRow>[] => [
      {
        id: "kind",
        header: "",
        accessorFn: (entry) => getKindLabel(entry.kind),
        width: "auto",
        cell: ({ row, getValue }) => (
          <Badge
            variant="light"
            color={row.original.kind === "unexpected" ? "negative" : "warning"}
            size="sm"
          >
            {String(getValue())}
          </Badge>
        ),
      },
      ...columns.map(
        (column, index): TreeTableColumnDef<DiffRow> => ({
          id: `column-${index}`,
          header: column.name,
          accessorFn: (entry) => formatValue(entry.row[column.name]),
          minWidth: 80,
          cell: ({ getValue }) => (
            <Ellipsified style={{ whiteSpace: "pre" }}>
              {String(getValue())}
            </Ellipsified>
          ),
        }),
      ),
    ],
    [columns],
  );

  const instance = useTreeTableInstance({
    data: rows,
    columns: tableColumns,
    getNodeId: (entry) => entry.id,
  });

  return (
    <TreeTable
      instance={instance}
      static
      ariaLabel={t`Differences of ${name}`}
    />
  );
}

function formatValue(value: DataTestRow[string] | undefined): string {
  if (value === undefined) {
    return "";
  }
  return typeof value === "string" && isAmbiguousText(value)
    ? JSON.stringify(value)
    : String(value);
}

function isAmbiguousText(text: string) {
  const singleSpacedText = text.trim().replace(/\s+/g, " ");
  return text === "" || text === "null" || text !== singleSpacedText;
}
