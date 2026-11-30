import { InteractiveQuestion } from "embedding-sdk-bundle/components/public/InteractiveQuestion";
import { NotFound } from "metabase/common/components/ErrorPages";
import { parseItem } from "metabase/embedding/permission-preview/item";
import { Box } from "metabase/ui";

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
      />
    </Box>
  );
}
