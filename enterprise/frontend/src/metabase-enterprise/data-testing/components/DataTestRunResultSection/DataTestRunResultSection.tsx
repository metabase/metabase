import { useMemo } from "react";
import { P, match } from "ts-pattern";
import { msgid, ngettext, t } from "ttag";

import { Link } from "metabase/common/components/Link";
import { ErrorSection } from "metabase/transforms/components/ErrorSection";
import type { BadgeColor, TreeTableColumnDef } from "metabase/ui";
import {
  Anchor,
  Badge,
  Box,
  Card,
  Divider,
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

import { RESULT_ROW_CAP } from "../../constants";
import {
  formatDataTestRunStatus,
  getExpectationAnchor,
  isFailedDataTestRunStatus,
  isShortenedText,
} from "../../utils";
import { getDataTestRowColumns } from "../DataTestRowColumns";

type DataTestRunResultSectionProps = {
  readonly result: DataTestRunStoredResult;
  readonly testUrl: string;
};

export function DataTestRunResultSection({
  result,
  testUrl,
}: DataTestRunResultSectionProps) {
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
  readonly expectation: TransformTestExpectationResult;
  readonly testUrl: string;
};

function ExpectationResult({ expectation, testUrl }: ExpectationResultProps) {
  const { name, status } = expectation;
  const error = expectation.status === "error" ? expectation.error : undefined;
  const { columns, rows, differingColumns, truncated, mayHaveMoreRows } =
    useMemo(() => getFindings(expectation), [expectation]);
  const rowCountLabel = getRowCountLabel(expectation);
  const mismatchLabel = getMismatchLabel(differingColumns);
  const hiddenRowsNote = getHiddenRowsNote(truncated, mayHaveMoreRows);
  const hasShortenedText = rows.some(({ row }) =>
    Object.values(row).some(isShortenedText),
  );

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
          {rowCountLabel !== null && (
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
      {error !== undefined && (
        <Box px="lg" pb="lg">
          <ErrorSection run={error} showTitle={false} />
        </Box>
      )}
      {mismatchLabel !== null && (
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
      {hiddenRowsNote !== null && (
        <>
          <Divider />
          <Text c="text-secondary" px="lg" py="md">
            {hiddenRowsNote}
          </Text>
        </>
      )}
      {hasShortenedText && (
        <>
          <Divider />
          <Text c="text-secondary" px="lg" py="md">
            {t`Long text values are shortened, so values shown as equal may differ.`}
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

type ExpectationFindings = {
  columns: readonly DataTestResultColumn[];
  rows: DiffRow[];
  differingColumns: readonly string[];
  truncated: number;
  mayHaveMoreRows: boolean;
};

const NO_FINDINGS: Readonly<ExpectationFindings> = {
  columns: [],
  rows: [],
  differingColumns: [],
  truncated: 0,
  mayHaveMoreRows: false,
};

function getFindings(
  expectation: TransformTestExpectationResult,
): Readonly<ExpectationFindings> {
  return match(expectation)
    .with(
      { status: "error" },
      { type: "empty", status: "passed" },
      () => NO_FINDINGS,
    )
    .with({ type: "empty" }, ({ columns, sample, truncated }) => ({
      columns,
      rows: getDiffRows("unexpected", sample),
      differingColumns: [],
      truncated,
      mayHaveMoreRows: truncated === 0 && sample.length === RESULT_ROW_CAP,
    }))
    .with({ type: "equals" }, (findings) => ({
      columns: findings.columns,
      rows: [
        ...getDiffRows("unexpected", findings["extra-rows"]),
        ...getDiffRows("missing", findings["missing-rows"]),
      ],
      differingColumns: findings["cell-mismatches"].map(
        (mismatch) => mismatch.column,
      ),
      truncated: findings.truncated,
      mayHaveMoreRows: false,
    }))
    .exhaustive();
}

function getDiffRows(kind: DiffRowKind, rows: readonly DataTestRow[]) {
  return rows.map(
    (row, index): DiffRow => ({
      id: `${kind}-${index}`,
      kind,
      row,
    }),
  );
}

function getRowCountLabel(expectation: TransformTestExpectationResult) {
  return match(expectation)
    .with({ status: P.union("passed", "error") }, () => null)
    .with({ type: "empty" }, () => t`Expected no rows`)
    .with({ type: "equals" }, (findings) => {
      const { actual, expected } = findings["row-counts"];
      return ngettext(
        msgid`Returned ${actual} row, expected ${expected}`,
        `Returned ${actual} rows, expected ${expected}`,
        actual,
      );
    })
    .exhaustive();
}

function getMismatchLabel(differingColumns: readonly string[]) {
  if (differingColumns.length === 0) {
    return null;
  }
  const columnNames = differingColumns.join(", ");
  return ngettext(
    msgid`Column that differs: ${columnNames}`,
    `Columns that differ: ${columnNames}`,
    differingColumns.length,
  );
}

function getHiddenRowsNote(truncated: number, mayHaveMoreRows: boolean) {
  if (truncated > 0) {
    return t`Some rows are not shown.`;
  }
  return mayHaveMoreRows ? t`There may be more rows.` : null;
}

const DIFF_ROW_KINDS: Readonly<
  Record<
    DiffRowKind,
    { readonly getLabel: () => string; readonly color: BadgeColor }
  >
> = {
  unexpected: { getLabel: () => t`Unexpected`, color: "negative" },
  missing: { getLabel: () => t`Missing`, color: "warning" },
};

type DiffTableProps = {
  readonly name: string;
  readonly columns: readonly DataTestResultColumn[];
  readonly rows: DiffRow[];
};

function DiffTable({ name, columns, rows }: DiffTableProps) {
  const tableColumns = useMemo(
    (): TreeTableColumnDef<DiffRow>[] => [
      {
        id: "kind",
        header: "",
        accessorFn: (entry) => DIFF_ROW_KINDS[entry.kind].getLabel(),
        width: "auto",
        cell: ({ row, getValue }) => (
          <Badge
            variant="light"
            color={DIFF_ROW_KINDS[row.original.kind].color}
            size="sm"
          >
            {String(getValue())}
          </Badge>
        ),
      },
      ...getDataTestRowColumns<DiffRow>(columns),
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
