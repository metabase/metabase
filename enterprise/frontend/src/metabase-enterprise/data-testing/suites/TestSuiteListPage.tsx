import type { Row } from "@tanstack/react-table";
import { useCallback, useMemo, useState } from "react";
import { jt, t } from "ttag";

import { DateTime } from "metabase/common/components/DateTime";
import { Link } from "metabase/common/components/Link";
import { ListEmptyState } from "metabase/common/components/ListEmptyState";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { DataStudioBreadcrumbs } from "metabase/common/data-studio/components/DataStudioBreadcrumbs";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import {
  PaneHeader,
  PanelHeaderTitle,
} from "metabase/common/data-studio/components/PaneHeader";
import { usePageTitle } from "metabase/hooks/use-page-title";
import { useNavigate } from "metabase/router";
import { POLLING_INTERVAL } from "metabase/transforms/constants";
import {
  Box,
  Card,
  Code,
  EntityNameCell,
  Icon,
  Stack,
  TextInput,
  TreeTable,
  type TreeTableColumnDef,
  useTreeTableInstance,
} from "metabase/ui";
import * as Urls from "metabase/urls";
import { EMPTY_CELL_PLACEHOLDER } from "metabase/utils/constants";
import { useListTestSuitesQuery } from "metabase-enterprise/api";
import type { TestSuite } from "metabase-types/api";

import { MB_CLI_NAME } from "../constants";
import { formatDataTestRunStatus, isFailedDataTestRunStatus } from "../utils";

import { isRunInProgress } from "./utils";

export function TestSuiteListPage() {
  usePageTitle(t`Test suites`);
  const { data: cachedSuites } = useListTestSuitesQuery();
  const {
    data: suites,
    isLoading,
    error,
  } = useListTestSuitesQuery(undefined, {
    pollingInterval: cachedSuites?.some((suite) =>
      isRunInProgress(suite.last_run),
    )
      ? POLLING_INTERVAL
      : undefined,
  });

  return (
    <PageContainer data-testid="test-suite-list">
      <PaneHeader
        title={<PanelHeaderTitle>{t`Test suites`}</PanelHeaderTitle>}
        icon="test_tube"
        breadcrumbs={
          <DataStudioBreadcrumbs>{t`Test suites`}</DataStudioBreadcrumbs>
        }
      />
      {suites === undefined ? (
        <LoadingAndErrorWrapper loading={isLoading} error={error} />
      ) : (
        <TestSuiteTable suites={suites} />
      )}
    </PageContainer>
  );
}

function TestSuiteTable({ suites }: { suites: TestSuite[] }) {
  const navigate = useNavigate();
  const [searchQuery, setSearchQuery] = useState("");
  const columns = useMemo(() => getColumns(), []);

  const handleRowActivate = useCallback(
    (row: Row<TestSuite>) => {
      navigate(Urls.dataStudioTestSuite(row.original.id));
    },
    [navigate],
  );

  const instance = useTreeTableInstance({
    data: suites,
    columns,
    getNodeId: (suite) => String(suite.id),
    globalFilter: searchQuery,
    onGlobalFilterChange: setSearchQuery,
    onRowActivate: handleRowActivate,
  });

  return (
    <Stack>
      <TextInput
        aria-label={t`Search test suites`}
        placeholder={t`Search...`}
        leftSection={<Icon name="search" />}
        bdrs="sm"
        value={searchQuery}
        onChange={(event) => setSearchQuery(event.target.value)}
      />
      <Card withBorder p={0}>
        <TreeTable
          instance={instance}
          emptyState={
            searchQuery ? (
              <ListEmptyState label={t`No test suites found`} />
            ) : (
              <ListEmptyState
                label={t`No test suites yet`}
                description={jt`Create test suites with the ${(
                  <Code key="mb">{MB_CLI_NAME}</Code>
                )} CLI or with git integration.`}
              />
            )
          }
          ariaLabel={t`Test suites`}
          renderRowLink={(row, props) => (
            <Link to={Urls.dataStudioTestSuite(row.original.id)} {...props} />
          )}
        />
      </Card>
    </Stack>
  );
}

function getColumns(): TreeTableColumnDef<TestSuite>[] {
  return [
    {
      id: "name",
      accessorKey: "name",
      header: t`Name`,
      minWidth: 240,
      cell: ({ row }) => (
        <EntityNameCell icon="test_tube" name={row.original.name} />
      ),
    },
    {
      id: "tests",
      header: t`Tests`,
      width: 100,
      accessorFn: (suite) => suite.members.length,
    },
    {
      id: "last-run",
      header: t`Last run`,
      minWidth: 200,
      accessorFn: (suite) => suite.last_run?.start_time,
      sortingFn: "datetime",
      sortDescFirst: true,
      sortUndefined: "last",
      cell: ({ row }) =>
        row.original.last_run != null ? (
          <DateTime value={row.original.last_run.start_time} unit="minute" />
        ) : (
          EMPTY_CELL_PLACEHOLDER
        ),
    },
    {
      id: "status",
      header: t`Status`,
      width: 140,
      accessorFn: (suite) =>
        suite.last_run != null
          ? formatDataTestRunStatus(suite.last_run.status)
          : undefined,
      sortUndefined: "last",
      cell: ({ row }) => {
        const lastRun = row.original.last_run;
        if (lastRun == null) {
          return EMPTY_CELL_PLACEHOLDER;
        }
        return (
          <Box
            c={
              isFailedDataTestRunStatus(lastRun.status)
                ? "feedback-negative"
                : undefined
            }
          >
            {formatDataTestRunStatus(lastRun.status)}
          </Box>
        );
      },
    },
  ];
}
