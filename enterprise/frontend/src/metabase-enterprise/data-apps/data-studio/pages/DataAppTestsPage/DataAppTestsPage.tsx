import { useState } from "react";
import { msgid, ngettext, t } from "ttag";

import { ListEmptyState } from "metabase/common/components/ListEmptyState";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import { PLUGIN_DEPENDENCIES } from "metabase/plugins";
import { useSetting } from "metabase/settings";
import { parseTimestampWithTimezone } from "metabase/transforms/utils";
import {
  Button,
  Group,
  Icon,
  Stack,
  TEST_RUN_TIME_FORMAT,
  TestResultSummary,
  Text,
  Title,
} from "metabase/ui";
import type { DataApp } from "metabase-types/api";

import { DataAppHeader } from "../../components/DataAppHeader";
import { useRouteDataApp } from "../../hooks/use-route-data-app";

import { DependencyTestTree } from "./DependencyTestTree";
import { TestFilters } from "./TestFilters";
import type {
  DependencyTests,
  FilteredDependency,
  Scope,
  TestStatus,
} from "./types";
import { useDependencyTests } from "./use-dependency-tests";
import { getLatestRunTime, getOutcome, getTestStatus } from "./utils";

export function DataAppTestsPage() {
  const { app, isLoading, error } = useRouteDataApp();
  if (isLoading || error != null || !app) {
    return <LoadingAndErrorWrapper loading={isLoading} error={error} />;
  }
  return <AppTests key={app.id} app={app} />;
}

function AppTests({ app }: { app: DataApp }) {
  const { rows, isLoading, itemsError, graphError, catalogError } =
    useDependencyTests(app);
  const hasError = itemsError || graphError || catalogError;
  return (
    <PageContainer gap="lg">
      <DataAppHeader app={app} />
      {isLoading && <LoadingAndErrorWrapper loading />}
      {itemsError && (
        <Text role="alert">{t`Couldn’t load the app’s collection.`}</Text>
      )}
      {graphError && (
        <Text role="alert">{t`Couldn’t load upstream dependencies. Only items from the app’s collection are shown.`}</Text>
      )}
      {catalogError && (
        <Text role="alert">{t`Some tests are unavailable.`}</Text>
      )}
      {!PLUGIN_DEPENDENCIES.isEnabled && (
        <Text c="text-secondary">{t`Showing items from the app’s collection only.`}</Text>
      )}
      {!isLoading && !hasError && !rows.length && (
        <ListEmptyState label={t`No dependencies found`} />
      )}
      {!isLoading && rows.length > 0 && (
        <Results
          rows={rows}
          partial={itemsError || graphError || !PLUGIN_DEPENDENCIES.isEnabled}
        />
      )}
    </PageContainer>
  );
}

function Results({
  rows,
  partial,
}: {
  rows: DependencyTests[];
  partial: boolean;
}) {
  const [scope, setScope] = useState<Scope>("all");
  const [statuses, setStatuses] = useState<TestStatus[]>([]);
  const scoped = rows.filter((row) => scope === "all" || scope === row.scope);
  const filtered: FilteredDependency[] = scoped.map((row) => {
    const visibleTests = row.tests.filter(
      (test) => !statuses.length || statuses.includes(getTestStatus(test)),
    );
    const visible = row.emptyStatus
      ? !statuses.length || statuses.includes(row.emptyStatus)
      : visibleTests.length > 0;
    return { ...row, visibleTests, visible };
  });
  return (
    <>
      <Title order={3}>{t`Test results`}</Title>
      <Summary
        rows={rows}
        partial={
          partial || rows.some((row) => row.emptyStatus === "unavailable")
        }
        filtered={scope !== "all" || statuses.length > 0}
      />
      <TestFilters
        rows={rows}
        scope={scope}
        onScopeChange={setScope}
        statuses={statuses}
        onChange={setStatuses}
      />
      {filtered.some((row) => row.visible) ? (
        <DependencyTestTree rows={filtered} incompleteDependencies={partial} />
      ) : (
        <Stack align="center">
          <Text>{t`No tests match these filters`}</Text>
          <Button
            onClick={() => {
              setStatuses([]);
              setScope("all");
            }}
          >{t`Clear filters`}</Button>
        </Stack>
      )}
    </>
  );
}

function Summary({
  rows,
  partial,
  filtered,
}: {
  rows: DependencyTests[];
  partial: boolean;
  filtered: boolean;
}) {
  const tests = rows.flatMap((row) => row.tests);
  const timezone = useSetting("system-timezone");
  const completed = tests.filter(
    (test) => test.run && test.run.status !== "started",
  );
  const latest = getLatestRunTime(completed);
  const total = rows.filter((row) => row.emptyStatus !== "unsupported").length;
  const covered = rows.filter((row) => row.tests.length > 0).length;
  const runs = completed.length;
  return (
    <TestResultSummary
      outcomes={tests.map(getOutcome)}
      incomplete={partial}
      details={
        <Group gap="lg">
          {filtered && (
            <Text size="sm" fw="bold">
              {partial
                ? t`Totals include all loaded tests`
                : t`Totals include all dependencies`}
            </Text>
          )}
          <Group gap="xs" c="text-secondary">
            <Icon name="time_history" size={15} aria-hidden />
            <Text size="sm" c="inherit">
              {runs
                ? ngettext(
                    msgid`Latest per test · ${runs} run`,
                    `Latest per test · ${runs} runs`,
                    runs,
                  )
                : t`Latest per test`}
            </Text>
          </Group>
          {latest && (
            <Text
              component="time"
              dateTime={latest}
              c="text-secondary"
              size="sm"
            >{t`Most recent run started ${parseTimestampWithTimezone(latest, timezone).format(TEST_RUN_TIME_FORMAT)}`}</Text>
          )}
          {!partial && total > 0 && (
            <Text size="sm" c="text-secondary">
              {total === 1
                ? covered === 1
                  ? t`1 testable dependency covered`
                  : t`1 untested dependency`
                : ngettext(
                    msgid`${covered} of ${total} testable dependency covered`,
                    `${covered} of ${total} testable dependencies covered`,
                    total,
                  )}
            </Text>
          )}
        </Group>
      }
    />
  );
}
