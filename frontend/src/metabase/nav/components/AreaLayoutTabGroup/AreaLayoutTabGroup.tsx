import type { ReactNode } from "react";

import { Stack, Text } from "metabase/ui";

import S from "./AreaLayoutTabGroup.module.css";

type AreaLayoutTabGroupProps = {
  label: string;
  children: ReactNode;
  mb?: string;
  showLabel: boolean;
};

export function AreaLayoutTabGroup({
  label,
  children,
  mb,
  showLabel,
}: AreaLayoutTabGroupProps) {
  return (
    <Stack component="section" gap="0" mb={mb} aria-label={label}>
      {showLabel && (
        <Text component="h4" className={S.groupHeading} px="sm">
          {label}
        </Text>
      )}
      {children}
    </Stack>
  );
}
