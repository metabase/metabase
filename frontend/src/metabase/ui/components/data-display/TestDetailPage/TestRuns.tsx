import type { ReactNode } from "react";

import EmptyDashboard from "assets/img/dashboard-empty.svg?component";

import { Group, Stack } from "../../layout";
import { Text } from "../../typography/Text";
import { Box } from "../../utils/Box";
import { Card } from "../Card";
import { Ellipsified } from "../Ellipsified";
import { SortableHeaderPill } from "../SortableHeaderPill";
import {
  TreeTable,
  type TreeTableColumnDef,
  useTreeTableInstance,
} from "../TreeTable";
import { type TestDestination, getTestLinkProps } from "../test-navigation";

import { type TestRunAction, TestRunButton } from "./TestRunButton";
import { TestRunFilters, type TestRunFiltersProps } from "./TestRunFilters";

export interface TestRunRow extends TestDestination {
  id: string | number;
  startedAt: string;
  startedAtMs?: number;
  endedAt: string;
  endedAtMs?: number | null;
  duration: string;
  durationMs?: number | null;
  status: string;
  failed?: boolean;
  runBy?: string;
}

export interface TestRunsProps extends TestRunFiltersProps {
  rows: TestRunRow[];
  labels: TestRunFiltersProps["labels"] & {
    duration: string;
    runBy?: string;
    table: string;
    empty: string;
  };
  runAction: TestRunAction;
  pagination?: ReactNode;
  timezone?: ReactNode;
  pending?: ReactNode;
}

export function TestRuns({
  rows,
  labels,
  filters,
  runAction,
  pagination,
  timezone,
  pending,
}: TestRunsProps) {
  return (
    <Stack
      gap="var(--test-card-padding, var(--mantine-spacing-lg))"
      miw={0}
      data-testid="data-test-runs"
    >
      <Group gap="xl" justify="space-between">
        <TestRunFilters filters={filters} labels={labels} />
        <Box ms="auto">
          <TestRunButton action={runAction} />
        </Box>
      </Group>
      {pending ?? (
        <>
          <Card withBorder p={0}>
            <RunTable rows={rows} labels={labels} timezone={timezone} />
          </Card>
          {pagination && <Group justify="end">{pagination}</Group>}
        </>
      )}
    </Stack>
  );
}

function RunTable({
  rows,
  labels,
  timezone,
}: Pick<TestRunsProps, "rows" | "labels" | "timezone">) {
  const columns: TreeTableColumnDef<TestRunRow>[] = [
    timeColumn("startedAt", labels.startedAt, timezone),
    timeColumn("endedAt", labels.endedAt, timezone),
    {
      id: "duration",
      header: labels.duration,
      width: 120,
      accessorFn: (row) => row.durationMs ?? undefined,
      sortUndefined: "last",
      cell: ({ row }) => row.original.duration,
    },
    {
      id: "status",
      header: labels.status,
      width: 120,
      accessorKey: "status",
      cell: ({ row }) => (
        <Box c={row.original.failed ? "feedback-negative" : undefined}>
          {row.original.status}
        </Box>
      ),
    },
  ];
  if (labels.runBy) {
    columns.push({
      id: "runBy",
      header: labels.runBy,
      width: "auto",
      accessorKey: "runBy",
      cell: ({ row }) => <Ellipsified>{row.original.runBy}</Ellipsified>,
    });
  }
  const instance = useTreeTableInstance({
    data: rows,
    columns,
    getNodeId: (row) => String(row.id),
    onRowActivate: ({ original }) => {
      if (original.onNavigate) {
        original.onNavigate();
      } else {
        window.location.assign(original.href);
      }
    },
  });
  return (
    <TreeTable
      instance={instance}
      ariaLabel={labels.table}
      renderRowLink={({ original }, props) => (
        <a {...props} {...getTestLinkProps(original)} />
      )}
      emptyState={
        <Stack
          p="var(--test-section-gap, var(--mantine-spacing-xxl))"
          gap="lg"
          align="center"
        >
          <EmptyDashboard width={100} height={100} aria-hidden />
          <Text
            role="status"
            c="text-secondary"
            ta="center"
            lh="1.25rem"
            mt="xxs"
          >
            {labels.empty}
          </Text>
        </Stack>
      }
    />
  );
}

function timeColumn(
  id: "startedAt" | "endedAt",
  label: string,
  timezone: ReactNode,
): TreeTableColumnDef<TestRunRow> {
  return {
    id,
    header: ({ column }) => (
      <Group gap="xxs" wrap="nowrap">
        <SortableHeaderPill
          name={label}
          sort={column.getIsSorted() || undefined}
        />
        {timezone}
      </Group>
    ),
    width: "auto",
    accessorFn: (row) => row[`${id}Ms`] ?? undefined,
    sortUndefined: "last",
    cell: ({ row }) => <Ellipsified>{row.original[id]}</Ellipsified>,
  };
}
