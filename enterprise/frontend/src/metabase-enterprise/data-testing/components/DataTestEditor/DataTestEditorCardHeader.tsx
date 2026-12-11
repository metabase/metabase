import type { ReactNode } from "react";

import { ActionIcon, Group, Icon } from "metabase/ui";
import type { IconName } from "metabase-types/api";

type DataTestEditorCardHeaderProps = {
  icon: IconName;
  removeLabel: string;
  actions?: ReactNode;
  children: ReactNode;
  onRemove: () => void;
};

export function DataTestEditorCardHeader({
  icon,
  removeLabel,
  actions,
  children,
  onRemove,
}: DataTestEditorCardHeaderProps) {
  return (
    <Group gap="sm" px="lg" py="sm" wrap="nowrap">
      <Icon name={icon} c="core-brand" />
      <Group gap={0} flex={1} wrap="nowrap">
        {children}
      </Group>
      {actions}
      <ActionIcon
        aria-label={removeLabel}
        variant="subtle"
        c="text-secondary"
        onClick={onRemove}
      >
        <Icon name="trash" />
      </ActionIcon>
    </Group>
  );
}
