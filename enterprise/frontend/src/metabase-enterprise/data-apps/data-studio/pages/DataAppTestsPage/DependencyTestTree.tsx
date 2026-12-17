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
import { formatDataTestRunStatus } from "metabase-enterprise/data-testing/utils";

import type { DependencyTests, SavedTest } from "./types";
import { countTests, getOutcome } from "./utils";

export function DependencyTestTree({ rows }: { rows: DependencyTests[] }) {
  const timezone = useSetting("system-timezone");

  function getTestRow(test: SavedTest): TestResultTreeRow {
    const { name, type, id, run } = test;
    const duration = getRunDurationMs(run);
    const started = run && parseTimestampWithTimezone(run.start_time, timezone);
    return {
      id: `${type}-${id}`,
      name,
      status: run ? formatDataTestRunStatus(run.status) : t`No result`,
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

  function getDependencyRow(row: DependencyTests): TestResultTreeRow {
    return {
      id: `${row.type}-${row.id}`,
      icon: row.icon,
      name: row.name,
      count: `${row.label} · ${countTests(row.tests.length)}`,
      outcomes: row.tests.map(getOutcome),
      children: row.tests.map(getTestRow),
    };
  }

  const tests = rows.flatMap((row) => row.tests);
  return (
    <TestResultTree
      rows={[
        {
          id: "direct",
          icon: "app",
          name: t`Direct dependencies`,
          count: countTests(tests.length),
          outcomes: tests.map(getOutcome),
          children: rows.map(getDependencyRow),
        },
      ]}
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
