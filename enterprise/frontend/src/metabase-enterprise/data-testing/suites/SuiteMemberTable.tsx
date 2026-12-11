import type { Row } from "@tanstack/react-table";
import { useCallback, useMemo } from "react";
import { t } from "ttag";

import { Link } from "metabase/common/components/Link";
import { ListEmptyState } from "metabase/common/components/ListEmptyState";
import { useNavigate } from "metabase/router";
import {
  Box,
  EntityNameCell,
  Tooltip,
  TreeTable,
  type TreeTableColumnDef,
  useTreeTableInstance,
} from "metabase/ui";
import * as Urls from "metabase/urls";
import { EMPTY_CELL_PLACEHOLDER } from "metabase/utils/constants";
import type {
  TestSuiteMemberStatus,
  TestSuiteRunStoredMember,
} from "metabase-types/api";

import { SuiteTestSubject } from "./components";
import type {
  SuiteCatalogTest,
  SuiteTestCatalog,
} from "./use-suite-test-catalog";
import {
  formatSuiteMemberResult,
  getTestTypeIcon,
  getTestTypeLabel,
  getUnavailableTestName,
  isFailedSuiteMemberResult,
} from "./utils";

export type SuiteMemberRow = {
  id: string;
  testType: string;
  testEntityId: string;
  name: string | undefined;
  memberStatus: TestSuiteMemberStatus | undefined;
  outcome: TestSuiteRunStoredMember | undefined;
};

type SuiteMemberTableProps = {
  rows: SuiteMemberRow[];
  catalog: SuiteTestCatalog;
  resultLabel: string;
  emptyMessage: string;
};

export function SuiteMemberTable({
  rows,
  catalog,
  resultLabel,
  emptyMessage,
}: SuiteMemberTableProps) {
  const navigate = useNavigate();
  const columns = useMemo(
    () => getColumns(catalog, resultLabel),
    [catalog, resultLabel],
  );

  const getRowUrl = useCallback(
    (row: SuiteMemberRow) => {
      const catalogTest = catalog.getTest(row.testType, row.testEntityId);
      const testUrl = catalogTest?.url;
      if (testUrl === undefined) {
        return undefined;
      }
      const runId = row.outcome?.data_test_run_id;
      return runId !== undefined ? Urls.dataTestRun(testUrl, runId) : testUrl;
    },
    [catalog],
  );

  const handleRowActivate = useCallback(
    (row: Row<SuiteMemberRow>) => {
      const url = getRowUrl(row.original);
      if (url !== undefined) {
        navigate(url);
      }
    },
    [getRowUrl, navigate],
  );

  const instance = useTreeTableInstance({
    data: rows,
    columns,
    getNodeId: (row) => row.id,
    onRowActivate: handleRowActivate,
  });

  return (
    <TreeTable
      instance={instance}
      emptyState={<ListEmptyState label={emptyMessage} />}
      ariaLabel={t`Tests`}
      isRowDisabled={(row) => getRowUrl(row.original) === undefined}
      renderRowLink={(row, props) => {
        const url = getRowUrl(row.original);
        return url !== undefined ? (
          <Link to={url} {...props} />
        ) : (
          props.children
        );
      }}
    />
  );
}

function getTestName(
  row: SuiteMemberRow,
  catalogTest: SuiteCatalogTest | undefined,
) {
  return (
    catalogTest?.test.name ??
    row.name ??
    getUnavailableTestName(row.memberStatus)
  );
}

function getColumns(
  catalog: SuiteTestCatalog,
  resultLabel: string,
): TreeTableColumnDef<SuiteMemberRow>[] {
  const getCatalogTest = (row: SuiteMemberRow) =>
    catalog.getTest(row.testType, row.testEntityId);

  return [
    {
      id: "name",
      header: t`Test`,
      minWidth: 240,
      accessorFn: (row) => getTestName(row, getCatalogTest(row)),
      cell: ({ row }) => {
        const catalogTest = getCatalogTest(row.original);
        const isUnavailable =
          catalogTest === undefined && row.original.name === undefined;
        return (
          <Tooltip label={getTestTypeLabel(row.original.testType)}>
            <Box miw={0}>
              <EntityNameCell
                icon={getTestTypeIcon(row.original.testType)}
                name={getTestName(row.original, catalogTest)}
                nameColor={isUnavailable ? "text-secondary" : undefined}
              />
            </Box>
          </Tooltip>
        );
      },
    },
    {
      id: "subject",
      header: t`What it tests`,
      minWidth: 160,
      enableSorting: false,
      cell: ({ row }) => (
        <SuiteTestSubject catalogTest={getCatalogTest(row.original)} />
      ),
    },
    {
      id: "result",
      header: resultLabel,
      width: 160,
      accessorFn: (row) =>
        row.outcome !== undefined
          ? formatSuiteMemberResult(row.outcome.status)
          : EMPTY_CELL_PLACEHOLDER,
      cell: ({ row }) => <MemberResult outcome={row.original.outcome} />,
    },
  ];
}

function MemberResult({
  outcome,
}: {
  outcome: TestSuiteRunStoredMember | undefined;
}) {
  if (outcome === undefined) {
    return <>{EMPTY_CELL_PLACEHOLDER}</>;
  }
  return (
    <Tooltip
      label={outcome.error?.message}
      disabled={outcome.error?.message == null}
    >
      <Box
        c={
          isFailedSuiteMemberResult(outcome.status)
            ? "feedback-negative"
            : undefined
        }
      >
        {formatSuiteMemberResult(outcome.status)}
      </Box>
    </Tooltip>
  );
}
