import { useDisclosure } from "@mantine/hooks";
import type { ReactNode } from "react";
import { t } from "ttag";

import { ConfirmModal } from "metabase/common/components/ConfirmModal";
import { Link } from "metabase/common/components/Link";
import {
  ActionIcon,
  Box,
  Ellipsified,
  Group,
  Icon,
  Menu,
  UnstyledButton,
} from "metabase/ui";
import type * as Lib from "metabase-lib";
import type { IconName, Segment } from "metabase-types/api";

import { useSegmentDraggable } from "../../segment-drag";

import { SegmentConditions } from "./SegmentConditions";
import S from "./SegmentRow.module.css";

/** Opening a segment's pages in Data Studio, and removing it. */
export type SegmentActions = {
  editUrl: string;
  revisionsUrl: string;
  onRemove: () => Promise<void>;
};

type SegmentRowProps = {
  segment: Segment;
  metadataProvider: Lib.MetadataProvider;
  actions: SegmentActions | null;
  onFilter: () => void;
};

/**
 * A segment, dragged by its name. A click on the name shows its conditions,
 * and another hides them.
 */
export const SegmentRow = ({
  segment,
  metadataProvider,
  actions,
  onFilter,
}: SegmentRowProps) => {
  const [isExpanded, { toggle }] = useDisclosure(false);
  const drag = useSegmentDraggable(segment.id);

  return (
    <Box
      className={S.row}
      role="listitem"
      aria-label={segment.name}
      data-dragging={drag.isDragging}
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
          p="xs"
        >
          <Icon name="grabber" size={12} c="icon-disabled" aria-hidden />
          <Icon name="segment" c="core-filter" aria-hidden />
          <UnstyledButton
            flex={1}
            miw={0}
            aria-expanded={isExpanded}
            onClick={toggle}
          >
            <Ellipsified lh="1.5rem">{segment.name}</Ellipsified>
          </UnstyledButton>
        </Group>
        <SegmentMenu actions={actions} onFilter={onFilter} />
      </Group>
      {isExpanded && (
        <Box px="sm" pb="sm" pt="xs">
          <SegmentConditions
            segment={segment}
            metadataProvider={metadataProvider}
          />
        </Box>
      )}
    </Box>
  );
};

type SegmentMenuProps = {
  actions: SegmentActions | null;
  onFilter: () => void;
};

const SegmentMenu = ({ actions, onFilter }: SegmentMenuProps) => {
  const [isConfirmOpen, { open: openConfirm, close: closeConfirm }] =
    useDisclosure(false);

  return (
    <>
      <Menu position="bottom-end">
        <Menu.Target>
          <ActionIcon
            size="sm"
            variant="subtle"
            aria-label={t`Segment actions`}
          >
            <Icon name="ellipsis" />
          </ActionIcon>
        </Menu.Target>
        <Menu.Dropdown>
          <Menu.Item leftSection={<Icon name="filter" />} onClick={onFilter}>
            {t`Filter by this segment`}
          </Menu.Item>
          {actions !== null && (
            <>
              <Menu.Divider />
              <NewTabMenuItem to={actions.editUrl} icon="pencil">
                {t`Edit in Data Studio`}
              </NewTabMenuItem>
              <NewTabMenuItem to={actions.revisionsUrl} icon="history">
                {t`Revision history`}
              </NewTabMenuItem>
              <Menu.Item
                c="feedback-negative"
                leftSection={<Icon name="trash" />}
                onClick={openConfirm}
              >
                {t`Remove segment`}
              </Menu.Item>
            </>
          )}
        </Menu.Dropdown>
      </Menu>
      {actions !== null && (
        <ConfirmModal
          title={t`Remove this segment?`}
          message={t`This segment will be permanently removed.`}
          opened={isConfirmOpen}
          confirmButtonText={t`Remove`}
          onClose={closeConfirm}
          onConfirm={async () => {
            await actions.onRemove();
            closeConfirm();
          }}
        />
      )}
    </>
  );
};

type NewTabMenuItemProps = {
  to: string;
  icon: IconName;
  children: ReactNode;
};

/** A menu link that opens in a new tab, so the analysis stays open. */
const NewTabMenuItem = ({ to, icon, children }: NewTabMenuItemProps) => (
  <Menu.Item
    component={Link}
    to={to}
    target="_blank"
    rel="noopener noreferrer"
    leftSection={<Icon name={icon} />}
  >
    {children}
  </Menu.Item>
);
