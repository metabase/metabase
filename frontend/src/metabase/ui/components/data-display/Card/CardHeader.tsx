import type { ReactNode } from "react";

import { Group } from "../../layout/Group";
import { Stack } from "../../layout/Stack";
import { Text } from "../../typography/Text";
import { Title } from "../../typography/Title";
import { Box } from "../../utils/Box";

export type CardHeaderProps = {
  title: ReactNode;
  /** Supporting text right under the title, such as a description or helper text. */
  description?: ReactNode;
  /** Supporting text in the top-right corner, such as a timestamp. */
  meta?: ReactNode;
};

/** Heading of the card layouts: a title, and supporting text under it or in the top-right corner. */
export function CardHeader({ title, description, meta }: CardHeaderProps) {
  return (
    <Group justify="space-between" align="flex-start" wrap="nowrap">
      <Stack gap="xs" miw={0}>
        <Title order={4} c="text-primary">
          {title}
        </Title>
        {description != null &&
          (typeof description === "string" ? (
            <Text c="text-secondary">{description}</Text>
          ) : (
            description
          ))}
      </Stack>
      {meta != null && (
        <Box flex="0 0 auto">
          {typeof meta === "string" ? (
            // Same line height as the title so the two share a baseline
            <Text size="sm" lh="1.25rem" c="text-secondary">
              {meta}
            </Text>
          ) : (
            meta
          )}
        </Box>
      )}
    </Group>
  );
}
