import type { ReactNode } from "react";

import { Box, Stack, Text, Title } from "metabase/ui";

import { ADD_DATA_CONTENT_MAX_WIDTH } from "../../../constants";

type AddDataEmptyStateProps = {
  title: string;
  subtitle: string;
  illustration: ReactNode;
  children?: ReactNode;
};

export function AddDataEmptyState({
  title,
  subtitle,
  illustration,
  children,
}: AddDataEmptyStateProps) {
  return (
    <Stack gap="xl" align="center" justify="center" pt="2.5rem">
      {illustration}
      <Box component="header" ta="center" maw={ADD_DATA_CONTENT_MAX_WIDTH}>
        <Title order={2} size="h4" mb="xxs">
          {title}
        </Title>
        <Text c="text-secondary">{subtitle}</Text>
      </Box>
      {children}
    </Stack>
  );
}
