import { Box, Card, Title } from "metabase/ui";

import { DataAppGuideContent } from "../DataAppGuideContent";
import { getDataAppGuideTitle } from "../title";

export function DataAppGuideCard() {
  return (
    <Box w="100%" maw="45rem" mx="auto">
      <Title mb="xxl" order={1} size="h2">
        {getDataAppGuideTitle()}
      </Title>
      <Card shadow="none" withBorder>
        <Box p="2.5rem">
          <DataAppGuideContent />
        </Box>
      </Card>
    </Box>
  );
}
