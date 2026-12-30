import { EmptyState } from "metabase/common/components/EmptyState";
import { Box, rem } from "metabase/ui";
import type { IconName } from "metabase-types/api";

type SearchEmptyStateProps = {
  message: string;
  icon: IconName;
  "data-testid"?: string;
};

export function SearchEmptyState({
  message,
  icon,
  "data-testid": testId,
}: SearchEmptyStateProps) {
  return (
    <Box mt={rem(64)} mb="xxl" data-testid={testId}>
      <EmptyState message={message} icon={icon} />
    </Box>
  );
}
