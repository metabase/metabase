import { useState } from "react";
import { msgid, ngettext, t } from "ttag";

import { ListEmptyState } from "metabase/common/components/ListEmptyState";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import { PLUGIN_DEPENDENCIES } from "metabase/plugins";
import { Text, Title } from "metabase/ui";
import type { DataApp } from "metabase-types/api";

import { DataAppHeader } from "../../components/DataAppHeader";
import { useRouteDataApp } from "../../hooks/use-route-data-app";

import { DependencyTestTree } from "./DependencyTestTree";
import { TestFilters } from "./TestFilters";
import type { DependencyTests, Scope } from "./types";
import { useDependencyTests } from "./use-dependency-tests";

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
  const scoped = rows.filter((row) => scope === "all" || scope === row.scope);
  const complete =
    !partial && !rows.some((row) => row.emptyStatus === "unavailable");
  const total = rows.filter((row) => row.emptyStatus !== "unsupported").length;
  const covered = rows.filter((row) => row.tests.length > 0).length;
  return (
    <>
      <Title order={3}>{t`Test results`}</Title>
      {complete && total > 0 && (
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
      <TestFilters rows={rows} scope={scope} onScopeChange={setScope} />
      <DependencyTestTree rows={scoped} incompleteDependencies={partial} />
    </>
  );
}
