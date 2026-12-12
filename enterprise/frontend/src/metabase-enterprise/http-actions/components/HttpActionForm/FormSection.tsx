import { type ReactNode, useId } from "react";

import { Stack, Text, Title } from "metabase/ui";

type FormSectionProps = {
  label: ReactNode;
  description?: ReactNode;
  children?: ReactNode;
};

/** A section of an action's page: a region named by its label. */
export function FormSection({
  label,
  description,
  children,
}: FormSectionProps) {
  const labelId = useId();

  return (
    <Stack component="section" aria-labelledby={labelId}>
      <Stack gap="sm">
        <Title id={labelId} order={4}>
          {label}
        </Title>
        {description != null && <Text c="text-secondary">{description}</Text>}
      </Stack>
      {children}
    </Stack>
  );
}
