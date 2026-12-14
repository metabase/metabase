import type { ReactNode } from "react";

import { Group, Stack, Text, Title } from "metabase/ui";

type DataTestSectionProps = {
  label: string;
  description: string;
  action?: ReactNode;
  children: ReactNode;
};

export function DataTestSection({
  label,
  description,
  action,
  children,
}: DataTestSectionProps) {
  return (
    <Stack component="section" aria-label={label}>
      <Group wrap="nowrap" justify="space-between">
        <Stack gap="xs" miw={0}>
          <Title order={4}>{label}</Title>
          <Text c="text-secondary">{description}</Text>
        </Stack>
        {action}
      </Group>
      <Stack gap="md">{children}</Stack>
    </Stack>
  );
}
