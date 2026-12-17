import { t } from "ttag";

import { ListEmptyState } from "metabase/common/components/ListEmptyState";
import { LoadingAndErrorWrapper } from "metabase/common/components/LoadingAndErrorWrapper";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import { Title } from "metabase/ui";
import type { DataApp } from "metabase-types/api";

import { DataAppHeader } from "../../components/DataAppHeader";
import { useRouteDataApp } from "../../hooks/use-route-data-app";

import { DependencyTestTree } from "./DependencyTestTree";
import { useDependencyTests } from "./use-dependency-tests";

export function DataAppTestsPage() {
  const { app, isLoading, error } = useRouteDataApp();
  if (isLoading || error != null || !app) {
    return <LoadingAndErrorWrapper loading={isLoading} error={error} />;
  }
  return <AppTests key={app.id} app={app} />;
}

function AppTests({ app }: { app: DataApp }) {
  const { rows, isLoading, error } = useDependencyTests(app);
  const tested = rows.filter((row) => row.tests.length > 0);
  return (
    <PageContainer gap="lg">
      <DataAppHeader app={app} />
      <LoadingAndErrorWrapper loading={isLoading} error={error} noWrapper>
        {tested.length > 0 ? (
          <>
            <Title order={3}>{t`Test results`}</Title>
            <DependencyTestTree rows={tested} />
          </>
        ) : (
          <ListEmptyState label={t`No tests found for this app’s collection`} />
        )}
      </LoadingAndErrorWrapper>
    </PageContainer>
  );
}
