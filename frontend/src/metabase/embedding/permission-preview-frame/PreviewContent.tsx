import { SdkQuestionDefaultView } from "embedding-sdk-bundle/components/private/SdkQuestionDefaultView";
import { InteractiveQuestion } from "embedding-sdk-bundle/components/public/InteractiveQuestion";
import { NotFound } from "metabase/common/components/ErrorPages";
import { parseItem } from "metabase/embedding/permission-preview/item";
import { Box, Stack } from "metabase/ui";

interface PreviewContentProps {
  item: string;
}

export function PreviewContent({ item }: PreviewContentProps) {
  const previewItem = parseItem(item);

  if (!previewItem) {
    return <NotFound />;
  }

  return (
    <Box h="100vh" px="md">
      <InteractiveQuestion
        questionId={previewItem.id}
        height="100%"
        withDownloads
        isSaveEnabled={false}
      >
        {/* The default layout shows the SQL parameters only to guest embeds, so add them above it. */}
        <Stack h="100%" gap={0}>
          <Box px="lg">
            <InteractiveQuestion.SqlParametersList />
          </Box>
          <SdkQuestionDefaultView height="100%" withChartTypeSelector />
        </Stack>
      </InteractiveQuestion>
    </Box>
  );
}
