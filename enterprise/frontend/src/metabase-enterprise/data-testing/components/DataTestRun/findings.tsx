import { P, match } from "ts-pattern";
import { msgid, ngettext, t } from "ttag";

import { ErrorSection } from "metabase/transforms/components/ErrorSection";
import {
  Badge,
  Box,
  Divider,
  TestDataRows,
  type TestRunFinding,
  Text,
} from "metabase/ui";
import type {
  DataTestResultColumn,
  DataTestRow,
  TransformTestExpectationResult,
} from "metabase-types/api";

import {
  formatDataTestRunStatus,
  formatValue,
  isFailedDataTestRunStatus,
  isShortenedText,
} from "../../utils";

export function getRunFinding(
  expectation: TransformTestExpectationResult,
): TestRunFinding {
  const { name, status } = expectation;
  const { columns, rows, differingColumns, truncated } =
    getFindings(expectation);
  const mismatchLabel = getMismatchLabel(differingColumns);
  const notes: string[] = [];
  if (truncated > 0) {
    notes.push(t`Some rows are not shown.`);
  }
  if (rows.some(({ row }) => Object.values(row).some(isShortenedText))) {
    notes.push(
      t`Long text values are shortened, so values shown as equal may differ.`,
    );
  }

  return {
    name,
    status: formatDataTestRunStatus(status),
    failed: isFailedDataTestRunStatus(status),
    description: getRowCountLabel(expectation) ?? undefined,
    notes,
    body: (
      <>
        {status === "error" && expectation.error && (
          <Box p="lg">
            <ErrorSection run={expectation.error} showTitle={false} />
          </Box>
        )}
        {mismatchLabel && (
          <Text c="text-secondary" px="lg" py="md">
            {mismatchLabel}
          </Text>
        )}
        {rows.length > 0 && (
          <>
            <Divider />
            <TestDataRows
              data={{
                format: "rows",
                columns,
                rows: rows.map(({ row }) => row),
              }}
              rowsLabel={t`Differences of ${name}`}
              formatValue={formatValue}
              renderRowLabel={(index) => {
                const entry = rows[index];
                if (!entry) {
                  return null;
                }
                const unexpected = entry.kind === "unexpected";
                return (
                  <Badge
                    variant="light"
                    color={unexpected ? "negative" : "warning"}
                    size="sm"
                  >
                    {unexpected ? t`Unexpected` : t`Missing`}
                  </Badge>
                );
              }}
            />
          </>
        )}
      </>
    ),
  };
}

type DiffRowKind = "unexpected" | "missing";

type DiffRow = {
  kind: DiffRowKind;
  row: DataTestRow;
};

type ExpectationFindings = {
  columns: readonly DataTestResultColumn[];
  rows: DiffRow[];
  differingColumns: readonly string[];
  truncated: number;
};

const NO_FINDINGS: Readonly<ExpectationFindings> = {
  columns: [],
  rows: [],
  differingColumns: [],
  truncated: 0,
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
    }))
    .exhaustive();
}

function getDiffRows(kind: DiffRowKind, rows: readonly DataTestRow[]) {
  return rows.map(
    (row): DiffRow => ({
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
