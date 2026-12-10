import type { Row } from "@tanstack/react-table";
import { useCallback, useMemo } from "react";
import { match } from "ts-pattern";
import { msgid, ngettext, t } from "ttag";

import { ListEmptyState } from "metabase/common/components/ListEmptyState";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { useNavigate } from "metabase/router";
import type { TreeTableColumnDef } from "metabase/ui";
import {
  Card,
  Ellipsified,
  Icon,
  Stack,
  Text,
  TreeTable,
  useTreeTableInstance,
} from "metabase/ui";
import * as Urls from "metabase/urls";
import { useListTestFixtureTestsQuery } from "metabase-enterprise/api";
import type {
  IconName,
  TestFixtureId,
  TestFixtureTest,
  TestFixtureTests,
} from "metabase-types/api";

type TestFixtureTestListProps = {
  fixtureId: TestFixtureId;
};

export function TestFixtureTestList({ fixtureId }: TestFixtureTestListProps) {
  const { data, isLoading, error } = useListTestFixtureTestsQuery(fixtureId);

  if (data === undefined) {
    return <LoadingAndErrorWrapper loading={isLoading} error={error} />;
  }

  return <TestFixtureTestTable fixtureTests={data} />;
}

type TestFixtureTestTableProps = {
  fixtureTests: TestFixtureTests;
};

function TestFixtureTestTable({ fixtureTests }: TestFixtureTestTableProps) {
  const { tests, unreadable_test_count: unreadableCount } = fixtureTests;
  const navigate = useNavigate();
  const columns = useMemo(() => getColumns(), []);

  const handleRowActivate = useCallback(
    (row: Row<TestFixtureTest>) => {
      const url = getTestUrl(row.original);
      if (url !== undefined) {
        navigate(url);
      }
    },
    [navigate],
  );

  const treeTableInstance = useTreeTableInstance({
    data: tests,
    columns,
    getNodeId: (test) => `${test.test_type}:${test.id}`,
    onRowActivate: handleRowActivate,
  });

  return (
    <Stack>
      <Card withBorder p={0}>
        <TreeTable
          instance={treeTableInstance}
          emptyState={
            <ListEmptyState
              label={
                unreadableCount > 0
                  ? getUnreadableLabel(unreadableCount)
                  : t`No tests use this fixture`
              }
            />
          }
          ariaLabel={t`Tests that use this fixture`}
          isRowDisabled={(row) => getTestUrl(row.original) === undefined}
          onRowClick={handleRowActivate}
        />
      </Card>
      {tests.length > 0 && unreadableCount > 0 && (
        <Text c="text-secondary">{getUnreadableLabel(unreadableCount)}</Text>
      )}
    </Stack>
  );
}

function getUnreadableLabel(count: number) {
  return ngettext(
    msgid`${count} test that you can't see uses this fixture.`,
    `${count} tests that you can't see use this fixture.`,
    count,
  );
}

type TestTypeDisplay = {
  label: string;
  icon: IconName;
};

function getTestTypeDisplay(test: TestFixtureTest): TestTypeDisplay {
  return match(test.test_type)
    .returnType<TestTypeDisplay>()
    .with("transform", () => ({
      label: t`Transform test`,
      icon: "transform",
    }))
    .with("card", () => ({ label: t`Metric test`, icon: "metric" }))
    .with("segment", () => ({
      label: t`Segment test`,
      icon: "segment",
    }))
    .with("action", () => ({ label: t`Action test`, icon: "bolt" }))
    .with("measure", () => ({ label: t`Measure test`, icon: "ruler" }))
    .exhaustive();
}

function getTestUrl(test: TestFixtureTest): string | undefined {
  return match(test)
    .with({ test_type: "transform" }, ({ subject_id, id }) =>
      Urls.transformTest(subject_id, id),
    )
    .with({ test_type: "card" }, ({ subject_id, id }) =>
      Urls.dataStudioMetricTest(subject_id, id),
    )
    .with({ test_type: "action" }, ({ subject_id, id }) =>
      Urls.dataStudioActionTest(subject_id, id),
    )
    .with({ test_type: "segment" }, ({ table_id, subject_id, id }) =>
      table_id != null
        ? Urls.dataStudioPublishedTableSegmentTest(table_id, subject_id, id)
        : undefined,
    )
    .with({ test_type: "measure" }, () => undefined)
    .exhaustive();
}

function getColumns(): TreeTableColumnDef<TestFixtureTest>[] {
  return [
    {
      id: "name",
      accessorKey: "name",
      header: t`Name`,
      minWidth: 200,
      cell: ({ row }) => (
        <Ellipsified>
          <Icon
            name={getTestTypeDisplay(row.original).icon}
            c="core-brand"
            mr="sm"
          />
          {row.original.name}
        </Ellipsified>
      ),
    },
    {
      id: "test_type",
      accessorFn: (test) => getTestTypeDisplay(test).label,
      header: t`Type`,
      minWidth: 160,
    },
  ];
}
