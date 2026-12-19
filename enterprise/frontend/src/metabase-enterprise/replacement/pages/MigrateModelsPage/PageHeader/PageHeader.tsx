import { t } from "ttag";

import { Link } from "metabase/common/components/Link";
import { DataStudioBreadcrumbs } from "metabase/common/data-studio/components/DataStudioBreadcrumbs";
import { PaneHeader } from "metabase/common/data-studio/components/PaneHeader";
import { Box, Text, Title } from "metabase/ui";
import * as Urls from "metabase/urls";

export function PageHeader() {
  return (
    <Box>
      <PaneHeader
        breadcrumbs={
          <DataStudioBreadcrumbs>
            <Link to={Urls.transformList()}>{t`Transforms`}</Link>
            {t`Migrate models`}
          </DataStudioBreadcrumbs>
        }
      />
      <Title order={2} mb="sm">{t`Convert your models to transforms`}</Title>
      <Text maw="38rem" mb="xxl">
        {t`Model persistence will stop working in a future release. Transforms replace it: a transform saves a query's results as a table in your database and refreshes it on a schedule.`}
      </Text>
      <Title order={4}>{t`Pick a model to convert`}</Title>
    </Box>
  );
}
