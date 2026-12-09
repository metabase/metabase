import { type ReactNode, useId } from "react";

import { Stack, Text, Title } from "metabase/ui";

type DefinitionSectionProps = {
  label: ReactNode;
  description?: ReactNode;
  children?: ReactNode;
};

/** A section of an action's page: a region named by its label. */
export function DefinitionSection({
  label,
  description,
  children,
}: DefinitionSectionProps) {
  const labelId = useId();

  return (
    <Stack component="section" aria-labelledby={labelId}>
      <Stack gap="sm">
        <Title id={labelId} order={4}>
          {label}
        </Title>
        {description !== undefined && (
          <Text c="text-secondary">{description}</Text>
        )}
      </Stack>
      {children}
    </Stack>
  );
}
