import { t } from "ttag";

import { PillTabNavigation } from "metabase/common/components/PillTabNavigation";
import {
  Button,
  Checkbox,
  Group,
  Icon,
  Popover,
  Stack,
  Text,
} from "metabase/ui";

import type { DependencyTests, SavedTest, Scope, TestStatus } from "./types";
import { formatStatus, getTestStatus } from "./utils";

type TestFiltersProps = {
  rows: DependencyTests[];
  active?: SavedTest;
  scope: Scope;
  onScopeChange: (scope: Scope) => void;
  statuses: TestStatus[];
  onChange: (statuses: TestStatus[]) => void;
};

export function TestFilters({
  rows,
  active,
  scope,
  onScopeChange,
  statuses,
  onChange,
}: TestFiltersProps) {
  const counts = new Map<TestStatus, number>();
  for (const row of rows) {
    if (scope !== "all" && row.scope !== scope) {
      continue;
    }
    const values = row.emptyStatus
      ? [row.emptyStatus]
      : row.tests.map((test) => getTestStatus(test, active));
    for (const value of values) {
      counts.set(value, (counts.get(value) ?? 0) + 1);
    }
  }
  const scopes = {
    all: t`All dependencies`,
    direct: t`Direct`,
    upstream: t`Upstream`,
  };
  return (
    <Group justify="space-between">
      <PillTabNavigation
        tabs={(["all", "direct", "upstream"] as const)
          .filter(
            (value) =>
              value === "all" ||
              value === scope ||
              rows.some((row) => row.scope === value),
          )
          .map((value) => ({
            label: scopes[value],
            isSelected: scope === value,
            onClick: () => {
              onScopeChange(value);
              onChange([]);
            },
          }))}
      />
      <Popover position="bottom-end" shadow="sm" trapFocus>
        <Popover.Target>
          <Button leftSection={<Icon name="filter" aria-hidden />}>
            {statuses.length ? t`Filter (${statuses.length})` : t`Filter`}
          </Button>
        </Popover.Target>
        <Popover.Dropdown p="lg">
          <Stack gap="md" miw="13rem">
            <Group justify="space-between">
              <Text fw="bold">{t`Status`}</Text>
              {!!statuses.length && (
                <Button
                  variant="subtle"
                  size="compact-sm"
                  onClick={() => onChange([])}
                >{t`Clear filters`}</Button>
              )}
            </Group>
            {[...new Set([...counts.keys(), ...statuses])].map((status) => (
              <Checkbox
                key={status}
                checked={statuses.includes(status)}
                label={`${formatStatus(status)} (${counts.get(status) ?? 0})`}
                onChange={(event) =>
                  onChange(
                    event.currentTarget.checked
                      ? [...statuses, status]
                      : statuses.filter((value) => value !== status),
                  )
                }
              />
            ))}
          </Stack>
        </Popover.Dropdown>
      </Popover>
    </Group>
  );
}
