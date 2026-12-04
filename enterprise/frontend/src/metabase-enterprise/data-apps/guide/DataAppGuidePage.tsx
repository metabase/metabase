import { t } from "ttag";

import { usePageTitle } from "metabase/hooks/use-page-title";
import { Box, Stack, Title } from "metabase/ui";

import {
  DataAppGuideContent,
  getDataAppGuideTitle,
} from "./DataAppGuideContent";

/** The `/data-apps` page in the main app: the steps to a first data app. */
export function DataAppGuidePage() {
  usePageTitle(t`Data apps`);

  return (
    <Box mih="100%" bg="background_page-primary" px="xl" pt="xxl" pb="6rem">
      <Stack gap="md" maw={592} mx="auto">
        <Title order={1} fz="1.75rem">
          {getDataAppGuideTitle()}
        </Title>
        <DataAppGuideContent />
      </Stack>
    </Box>
  );
}
