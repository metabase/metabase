import { type ReactNode, useId } from "react";

import { Card, Group, Stack, Text, Title } from "metabase/ui";

type TitleSectionProps = {
  label?: ReactNode;
  description?: ReactNode;
  actions?: ReactNode;
  children?: ReactNode;
  /** A region landmark named by its label, with its children on the page instead of in a card. */
  asRegion?: boolean;
  "data-testid"?: string;
};

export function TitleSection({
  label,
  description,
  actions,
  children,
  asRegion = false,
  "data-testid": dataTestId,
}: TitleSectionProps) {
  const labelId = useId();

  return (
    <Stack
      component="section"
      aria-labelledby={asRegion && label ? labelId : undefined}
      data-testid={dataTestId}
    >
      <Group justify="space-between" wrap="nowrap">
        <Stack flex={1} gap="sm">
          {label && (
            <Title id={labelId} order={4}>
              {label}
            </Title>
          )}
          {description != null && <Text c="text-secondary">{description}</Text>}
        </Stack>
        {actions}
      </Group>
      {asRegion ? (
        children
      ) : (
        <Card p={0} shadow="none" withBorder data-testid="title-section-card">
          {children}
        </Card>
      )}
    </Stack>
  );
}
