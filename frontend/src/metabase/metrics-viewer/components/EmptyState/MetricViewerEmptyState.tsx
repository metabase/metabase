import type { JSX } from "react";
import { t } from "ttag";

import lineChartImage from "assets/img/empty-states/visualizations/line.svg?url";
import CS from "metabase/css/core/index.css";
import { Box, Center, Stack, Text, Title } from "metabase/ui";

function MetricsViewerEmptyStateLayout({
  title,
  description,
}: {
  title?: string;
  description: string;
}): JSX.Element {
  return (
    <Center flex={1}>
      <Stack>
        <Box maw="20rem" mb="1.5rem">
          <img
            className={CS.pointerEventsNone}
            src={lineChartImage}
            alt={t`Line chart illustration`}
          />
        </Box>
        <Stack gap="0.5rem" maw="25rem" ta="center" align="center">
          {title && <Title order={4}>{title}</Title>}
          <Text c="text-secondary">{description}</Text>
        </Stack>
      </Stack>
    </Center>
  );
}

export function MetricsViewerEmptyState({
  description = t`Use the search above to find and select metrics.`,
  hideTitle = false,
}: {
  description?: string;
  hideTitle?: boolean;
} = {}): JSX.Element {
  return (
    <MetricsViewerEmptyStateLayout
      title={hideTitle ? undefined : t`Start exploring`}
      description={description}
    />
  );
}

export function MetricsViewerNoDimensionBreakoutEmptyState(): JSX.Element {
  return (
    <MetricsViewerEmptyStateLayout
      title={t`Select a dimension to explore`}
      description={t`Pick a dimension using the + button above to see how your metrics trend and break down.`}
    />
  );
}
