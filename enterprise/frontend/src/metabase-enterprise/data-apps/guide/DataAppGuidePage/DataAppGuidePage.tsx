import { t } from "ttag";

import { usePageTitle } from "metabase/hooks/use-page-title";
import { Box, Stack, Title } from "metabase/ui";

import { DataAppGuideContent } from "../DataAppGuideContent";
import { getDataAppGuideTitle } from "../title";

export function DataAppGuidePage() {
  usePageTitle(t`Data apps`);

  return (
    <Box mih="100%" bg="background_page-primary" px="xl" pt="xxl" pb="6rem">
      <Stack gap="md" maw="37rem" mx="auto">
        <Title order={1} fz="1.75rem">
          {getDataAppGuideTitle()}
        </Title>
        <DataAppGuideContent />
      </Stack>
    </Box>
  );
}
