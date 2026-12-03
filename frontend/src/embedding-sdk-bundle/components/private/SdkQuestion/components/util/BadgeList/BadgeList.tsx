import type { Key } from "react";

import { Group, Paper } from "metabase/ui";

import { AddBadgeListItem } from "./AddBadgeListItem";
import { BadgeListItem } from "./BadgeListItem";

export type BadgeListProps<T> = {
  items: {
    id: Key;
    name: string;
    item: T;
  }[];
  onSelectItem?: (item: T, index: number) => void;
  onAddItem?: (item?: T) => void;
  onRemoveItem?: (item: T, index: number) => void;
  addButtonLabel?: string;
};

export const BadgeList = <T,>({
  items,
  onSelectItem,
  onAddItem,
  onRemoveItem,
  addButtonLabel,
}: BadgeListProps<T>) => (
  <Paper p="lg" w="30rem" bg="background_page-primary">
    <Group gap="sm">
      {items.map(({ id, name, item }, index) => (
        <BadgeListItem
          key={id}
          onClick={() => onSelectItem?.(item, index)}
          onRemoveItem={() => onRemoveItem?.(item, index)}
          name={name}
        />
      ))}
      {addButtonLabel && (
        <AddBadgeListItem name={addButtonLabel} onClick={() => onAddItem?.()} />
      )}
    </Group>
  </Paper>
);
