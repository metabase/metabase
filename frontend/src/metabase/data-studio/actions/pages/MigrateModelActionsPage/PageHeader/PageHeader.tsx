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
            <Link to={Urls.dataStudioActions()}>{t`Data actions`}</Link>
            {t`Migrate model actions`}
          </DataStudioBreadcrumbs>
        }
      />
      <Title
        order={2}
        mb="sm"
      >{t`Convert your model actions to data actions`}</Title>
      <Text maw="38rem" mb="xxl">
        {t`Data actions write to your database without a model, and live in folders of their own. We'll be gradually phasing out model actions in favor of data actions because they are easier to find, organize and reuse.`}
      </Text>
      <Title order={4}>{t`Pick an action to convert`}</Title>
    </Box>
  );
}
