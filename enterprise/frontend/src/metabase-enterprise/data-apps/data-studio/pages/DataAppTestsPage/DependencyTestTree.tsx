import { msgid, ngettext, t } from "ttag";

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
import * as Urls from "metabase/urls";
import { useTestLink } from "metabase-enterprise/data-testing/hooks/use-test-link";

import type { FilteredDependency, SavedTest } from "./types";
import { countTests, formatStatus, getOutcome, isActiveTest } from "./utils";

type DependencyTestTreeProps = {
  appSlug: string;
  rows: FilteredDependency[];
  incompleteDependencies: boolean;
  active?: SavedTest;
  busy: boolean;
  onRun: (tests: SavedTest[]) => void;
};

export function DependencyTestTree({
  appSlug,
  rows,
  incompleteDependencies,
  active,
  busy,
  onRun,
}: DependencyTestTreeProps) {
  const link = useTestLink();
  const timezone = useSetting("system-timezone");

  function getTestRow(test: SavedTest): TestResultTreeRow {
    const { url, name, type, id } = test;
    const pending = isActiveTest(test, active);
    const run = pending ? null : test.run;
    const duration = getRunDurationMs(run);
    const started = run && parseTimestampWithTimezone(run.start_time, timezone);
    const runUrl =
      url && run && run.status !== "started"
        ? Urls.dataTestRun(url, run.id)
        : undefined;
    return {
      id: `${type}-${id}`,
      name,
      action: url
        ? { kind: "open", title: t`Open test`, ...link(url) }
        : undefined,
      result: runUrl
        ? link(
            run?.status === "failed"
              ? `${runUrl}?dataApp=${encodeURIComponent(appSlug)}`
              : runUrl,
          )
        : undefined,
      status: pending ? t`Running…` : formatStatus(run?.status ?? "none"),
      muted: !pending && !run,
      outcome: getOutcome(test, active),
      duration:
        duration != null && duration >= 0
          ? formatTestRunDuration(duration)
          : undefined,
      message: started?.isValid()
        ? started.format(TEST_RUN_TIME_FORMAT)
        : undefined,
      run: test.canRun
        ? {
            label: t`Run test ${name}`,
            disabled: busy,
            loading: pending,
            onRun: () => onRun([test]),
          }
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
    const runnable = dependencies
      .flatMap((row) => row.visibleTests)
      .filter((test) => test.canRun);
    const count = runnable.length;
    return {
      name,
      count: incomplete ? undefined : countTests(tests.length),
      outcomes: tests.map((test) => getOutcome(test, active)),
      incomplete,
      run: count
        ? {
            label: ngettext(
              msgid`Run ${count} test in ${name}`,
              `Run ${count} tests in ${name}`,
              count,
            ),
            disabled: busy,
            onRun: () => onRun(runnable),
          }
        : undefined,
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
