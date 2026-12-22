import { useDisclosure } from "@mantine/hooks";
import type { ReactNode } from "react";

import {
  ActionIcon,
  Box,
  Ellipsified,
  Group,
  Icon,
  Menu,
  UnstyledButton,
} from "metabase/ui";

import { useSegmentDraggable } from "../../segment-drag";
import type { SegmentItem } from "../../segments";

import S from "./SegmentItemRow.module.css";

type SegmentItemRowProps = {
  item: SegmentItem;
  name: string;
  /** Whether it's only a suggestion, not something saved. */
  isSuggested?: boolean;
  /** The label of the menu's button. */
  menuLabel: string;
  menuItems: ReactNode;
  /** What a click on the name shows. */
  renderDetails: () => ReactNode;
};

/**
 * A row of the segments panel, dragged by its name. A click on the name shows
 * its details, and another hides them.
 */
export const SegmentItemRow = ({
  item,
  name,
  isSuggested = false,
  menuLabel,
  menuItems,
  renderDetails,
}: SegmentItemRowProps) => {
  const [isExpanded, { toggle }] = useDisclosure(false);
  const drag = useSegmentDraggable(item);

  return (
    <Box
      className={S.row}
      role="listitem"
      aria-label={name}
      data-dragging={drag.isDragging}
      data-suggested={isSuggested}
      bdrs="md"
    >
      <Group gap="xs" wrap="nowrap" pr="xs">
        <Group
          ref={drag.setNodeRef}
          {...drag.listeners}
          className={S.handle}
          flex={1}
          miw={0}
          gap="sm"
          wrap="nowrap"
          px="xs"
        >
          <Icon name="grabber" size={12} c="icon-disabled" aria-hidden />
          <SegmentItemIcon isSuggested={isSuggested} />
          <UnstyledButton
            flex={1}
            miw={0}
            py="xs"
            aria-expanded={isExpanded}
            onClick={toggle}
          >
            <Ellipsified lh="1.5rem">{name}</Ellipsified>
          </UnstyledButton>
        </Group>
        <Menu position="bottom-end">
          <Menu.Target>
            <ActionIcon size="sm" variant="subtle" aria-label={menuLabel}>
              <Icon name="ellipsis" />
            </ActionIcon>
          </Menu.Target>
          <Menu.Dropdown>{menuItems}</Menu.Dropdown>
        </Menu>
      </Group>
      {isExpanded && (
        <Box px="sm" pb="sm" pt="xs">
          {renderDetails()}
        </Box>
      )}
    </Box>
  );
};

type SegmentItemIconProps = {
  isSuggested: boolean;
};

export const SegmentItemIcon = ({ isSuggested }: SegmentItemIconProps) => (
  <Icon
    name="segment"
    c={isSuggested ? "icon-disabled" : "core-filter"}
    aria-hidden
  />
);

type FilterMenuItemProps = {
  children: ReactNode;
  onClick: () => void;
};

export const FilterMenuItem = ({ children, onClick }: FilterMenuItemProps) => (
  <Menu.Item leftSection={<Icon name="filter" />} onClick={onClick}>
    {children}
  </Menu.Item>
);
