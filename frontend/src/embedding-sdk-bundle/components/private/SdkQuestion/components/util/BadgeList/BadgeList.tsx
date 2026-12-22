import { Group, Paper } from "metabase/ui";

import { AddBadgeListItem } from "./AddBadgeListItem";
import { BadgeListItem } from "./BadgeListItem";

export type BadgeListProps<T> = {
  items: {
    name: string;
    item: T;
    isRemovable?: boolean;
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
      {items.map(({ name, item, isRemovable = true }, index) => (
        <BadgeListItem
          key={`${name}/${index}`}
          onClick={() => onSelectItem?.(item, index)}
          onRemoveItem={
            isRemovable && onRemoveItem
              ? () => onRemoveItem(item, index)
              : undefined
          }
          name={name}
        />
      ))}
      {addButtonLabel && (
        <AddBadgeListItem name={addButtonLabel} onClick={() => onAddItem?.()} />
      )}
    </Group>
  </Paper>
);
