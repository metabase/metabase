import type { Row } from "@tanstack/react-table";
import { useCallback, useMemo } from "react";
import { P, match } from "ts-pattern";
import { msgid, ngettext, t } from "ttag";

import { Link } from "metabase/common/components/Link";
import { ListEmptyState } from "metabase/common/components/ListEmptyState";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { modelIconMap } from "metabase/common/utils/icon";
import { useNavigate } from "metabase/router";
import type { RenderRowLink, TreeTableColumnDef } from "metabase/ui";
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

import { getTableItemTestUrlOutsideSubject } from "../../table-items";

type TestFixtureTestListProps = {
  fixtureId: TestFixtureId;
};

export function TestFixtureTestList({ fixtureId }: TestFixtureTestListProps) {
  const { data, isLoading, error } = useListTestFixtureTestsQuery(fixtureId, {
    refetchOnMountOrArgChange: true,
  });

  if (data === undefined) {
    return <LoadingAndErrorWrapper loading={isLoading} error={error} />;
  }

  return <TestFixtureTestTable fixtureTests={data} />;
}

const renderRowLink: RenderRowLink<TestFixtureTest> = (row, props) => {
  const url = getTestUrl(row.original);
  return url !== undefined ? <Link to={url} {...props} /> : props.children;
};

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
          renderRowLink={renderRowLink}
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
    msgid`${count} test that you can't read uses this fixture.`,
    `${count} tests that you can't read use this fixture.`,
    count,
  );
}

type TestTypeDisplay = {
  label: string;
  icon: IconName;
};

function getTestTypeDisplay(test: TestFixtureTest): TestTypeDisplay {
  return match(test)
    .returnType<TestTypeDisplay>()
    .with({ test_type: "transform" }, () => ({
      label: t`Transform test`,
      icon: modelIconMap.transform,
    }))
    .with({ test_type: "card", card_type: "metric" }, () => ({
      label: t`Metric test`,
      icon: modelIconMap.metric,
    }))
    .with({ test_type: "card", card_type: "model" }, () => ({
      label: t`Model test`,
      icon: modelIconMap.model,
    }))
    .with({ test_type: "card", card_type: P.union("question", null) }, () => ({
      label: t`Question test`,
      icon: modelIconMap.question,
    }))
    .with({ test_type: "segment" }, () => ({
      label: t`Segment test`,
      icon: modelIconMap.segment,
    }))
    .with({ test_type: "action" }, () => ({
      label: t`Action test`,
      icon: modelIconMap.action,
    }))
    .with({ test_type: "measure" }, () => ({
      label: t`Measure test`,
      icon: modelIconMap.measure,
    }))
    .exhaustive();
}

function getTestUrl(test: TestFixtureTest): string | undefined {
  return match(test)
    .with({ test_type: "transform" }, ({ subject_id, id }) =>
      Urls.transformTest({ id: subject_id }, id),
    )
    .with({ test_type: "card", card_type: "metric" }, ({ subject_id, id }) =>
      Urls.dataStudioMetricTest({ id: subject_id }, id),
    )
    .with({ test_type: "card" }, () => undefined)
    .with({ test_type: "action" }, ({ subject_id, id }) =>
      Urls.dataStudioActionTest({ id: subject_id }, id),
    )
    .with({ test_type: P.union("segment", "measure") }, (tableItemTest) =>
      getTableItemTestUrlOutsideSubject({
        kind: tableItemTest.test_type,
        table: tableItemTest.table,
        item: { id: tableItemTest.subject_id },
        testId: tableItemTest.id,
      }),
    )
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
