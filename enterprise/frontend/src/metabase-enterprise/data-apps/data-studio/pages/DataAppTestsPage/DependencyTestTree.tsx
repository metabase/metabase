import { t } from "ttag";

import { useSetting } from "metabase/settings";
import {
  getRunDurationMs,
  parseTimestampWithTimezone,
} from "metabase/transforms/utils";
import {
  TEST_RUN_TIME_FORMAT,
  TestResultTree,
  type TestResultTreeRow,
  formatTestRunDuration,
} from "metabase/ui";

import type { FilteredDependency, SavedTest } from "./types";
import { countTests, formatStatus, getOutcome, getTestStatus } from "./utils";

type DependencyTestTreeProps = {
  rows: FilteredDependency[];
  incompleteDependencies: boolean;
};

export function DependencyTestTree({
  rows,
  incompleteDependencies,
}: DependencyTestTreeProps) {
  const timezone = useSetting("system-timezone");

  function getTestRow(test: SavedTest): TestResultTreeRow {
    const { name, type, id, run } = test;
    const duration = getRunDurationMs(run);
    const started = run && parseTimestampWithTimezone(run.start_time, timezone);
    return {
      id: `${type}-${id}`,
      name,
      status: formatStatus(getTestStatus(test)),
      muted: !run,
      outcome: getOutcome(test),
      duration:
        duration != null && duration >= 0
          ? formatTestRunDuration(duration)
          : undefined,
      message: started?.isValid()
        ? started.format(TEST_RUN_TIME_FORMAT)
        : undefined,
    };
  }

  function group(
    name: string,
    dependencies: FilteredDependency[],
    partial = false,
  ) {
    const tests = dependencies.flatMap((row) => row.tests);
    const incomplete =
      partial || dependencies.some((row) => row.emptyStatus === "unavailable");
    return {
      name,
      count: incomplete ? undefined : countTests(tests.length),
      outcomes: tests.map(getOutcome),
      incomplete,
    };
  }

  function getDependencyRow(row: FilteredDependency): TestResultTreeRow {
    const { name, label, tests, emptyStatus } = row;
    const base = { id: `${row.type}-${row.id}`, icon: row.icon, name };
    if (emptyStatus) {
      return {
        ...base,
        count: label,
        muted: true,
        status: formatStatus(emptyStatus),
      };
    }
    return {
      ...base,
      ...group(name, [row]),
      count: `${label} · ${countTests(tests.length)}`,
      children: row.visibleTests.map(getTestRow),
    };
  }

  const groups: TestResultTreeRow[] = [];
  for (const scope of ["direct", "upstream"] as const) {
    const dependencies = rows.filter((row) => row.scope === scope);
    const visible = dependencies.filter((row) => row.visible);
    if (!visible.length) {
      continue;
    }
    const name =
      scope === "direct" ? t`Direct dependencies` : t`Upstream dependencies`;
    groups.push({
      id: scope,
      icon: scope === "direct" ? "app" : "dependencies",
      ...group(name, dependencies, incompleteDependencies),
      children: visible.map(getDependencyRow),
    });
  }
  return (
    <TestResultTree
      rows={groups}
      labels={{
        tree: t`Test results`,
        name: t`Test`,
        status: t`Status`,
        duration: t`Duration`,
        message: t`Last run`,
      }}
    />
  );
}
