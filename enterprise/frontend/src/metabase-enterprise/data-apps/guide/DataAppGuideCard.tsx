import { Box, Card, Stack, Title } from "metabase/ui";

import {
  DataAppGuideContent,
  getDataAppGuideTitle,
} from "./DataAppGuideContent";

/** The guide for Data Studio, framed like the Data Studio guide page: a title above a bordered card. */
export function DataAppGuideCard() {
  return (
    <Box w="100%" maw="45rem" mx="auto">
      <Title mb="xxl" order={2}>
        {getDataAppGuideTitle()}
      </Title>
      <Card shadow="none" withBorder>
        <Stack p="2.5rem" gap="md">
          <DataAppGuideContent />
        </Stack>
      </Card>
    </Box>
  );
}
