import { t } from "ttag";

import { DataStudioBreadcrumbs } from "metabase/common/data-studio/components/DataStudioBreadcrumbs";
import { PageContainer } from "metabase/common/data-studio/components/PageContainer";
import { PaneHeader } from "metabase/common/data-studio/components/PaneHeader";
import { usePageTitle } from "metabase/hooks/use-page-title";

import { HttpActionsTabs } from "../../components/HttpActionsTabs";

export function VariableListPage() {
  usePageTitle(t`Variables`);

  return (
    <PageContainer data-testid="http-action-variables-page" gap={0}>
      <PaneHeader
        breadcrumbs={
          <DataStudioBreadcrumbs>{t`HTTP actions`}</DataStudioBreadcrumbs>
        }
        tabs={<HttpActionsTabs />}
      />
    </PageContainer>
  );
}
