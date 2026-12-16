import type { Row } from "@tanstack/react-table";
import {
  type KeyboardEvent,
  type MouseEvent,
  useCallback,
  useMemo,
} from "react";
import { t } from "ttag";

import { EntityIdCopyButton } from "metabase/common/components/EntityIdFooter";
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
  TestSuiteMember,
  TestSuiteRunStoredMember,
} from "metabase-types/api";

import { SuiteTestSubject } from "./components";
import {
  formatSuiteMemberResult,
  getSuiteMemberName,
  getSuiteMemberUrl,
  getTestTypeIcon,
  getTestTypeLabel,
  isFailedSuiteMemberResult,
} from "./utils";

export type SuiteMemberRow = {
  id: string;
  testType: string;
  testEntityId: string;
  member: TestSuiteMember | undefined;
  outcome: TestSuiteRunStoredMember | undefined;
};

type SuiteMemberTableProps = {
  rows: SuiteMemberRow[];
  resultLabel: string;
  emptyMessage: string;
};

function getRowUrl(row: SuiteMemberRow) {
  const testUrl = getSuiteMemberUrl(row.member);
  if (testUrl === undefined) {
    return undefined;
  }
  const runId = row.outcome?.data_test_run_id;
  return runId !== undefined ? Urls.dataTestRun(testUrl, runId) : testUrl;
}

export function SuiteMemberTable({
  rows,
  resultLabel,
  emptyMessage,
}: SuiteMemberTableProps) {
  const navigate = useNavigate();
  const columns = useMemo(() => getColumns(resultLabel), [resultLabel]);

  const handleRowActivate = useCallback(
    (row: Row<SuiteMemberRow>) => {
      const url = getRowUrl(row.original);
      if (url !== undefined) {
        navigate(url);
      }
    },
    [navigate],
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

function getColumns(resultLabel: string): TreeTableColumnDef<SuiteMemberRow>[] {
  return [
    {
      id: "name",
      header: t`Test`,
      minWidth: 240,
      accessorFn: (row) => getSuiteMemberName(row.member),
      cell: ({ row }) => (
        <Tooltip label={getTestTypeLabel(row.original.testType)}>
          <Box miw={0}>
            <EntityNameCell
              icon={getTestTypeIcon(row.original.testType)}
              name={getSuiteMemberName(row.original.member)}
              nameColor={
                row.original.member?.status === "readable"
                  ? undefined
                  : "text-secondary"
              }
            />
          </Box>
        </Tooltip>
      ),
    },
    {
      id: "subject",
      header: t`What it tests`,
      minWidth: 160,
      enableSorting: false,
      cell: ({ row }) => <SuiteTestSubject member={row.original.member} />,
    },
    {
      id: "entity-id",
      header: t`Entity ID`,
      minWidth: 160,
      enableSorting: false,
      cell: ({ row }) => (
        <Box
          miw={0}
          onClick={stopRowNavigation}
          onKeyDown={stopRowKeyboardNavigation}
        >
          <EntityIdCopyButton entityId={row.original.testEntityId} />
        </Box>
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

function stopRowNavigation(event: MouseEvent) {
  event.preventDefault();
  event.stopPropagation();
}

function stopRowKeyboardNavigation(event: KeyboardEvent) {
  event.stopPropagation();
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
