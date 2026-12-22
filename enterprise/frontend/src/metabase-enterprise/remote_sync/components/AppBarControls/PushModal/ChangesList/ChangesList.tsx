import cx from "classnames";
import { Fragment, type ReactNode } from "react";
import { t } from "ttag";

import { UserAvatar } from "metabase/common/components/UserAvatar";
import {
  Box,
  Divider,
  Group,
  Icon,
  Stack,
  type StackProps,
  Text,
  UnstyledButton,
} from "metabase/ui";
import { getRelativeTime } from "metabase/utils/time-dayjs";
import type {
  RemoteSyncDirtyItem,
  RemoteSyncDirtyItemKey,
} from "metabase-types/api";

import { getModelIcon } from "../../../../utils";
import { EditorAvatars } from "../EditorAvatars";
import { SummaryLine } from "../SummaryLine";
import type { ChangesGrouping } from "../types";
import { getEditorName } from "../utils";

import S from "./ChangesList.module.css";
import {
  type ChangesGroup,
  type ChangesItem,
  type EditorGroup,
  getStatusColor,
  getStatusIcon,
  groupChanges,
  groupChangesByEditor,
} from "./utils";

type ChangesListProps = {
  entities: RemoteSyncDirtyItem[];
  grouping?: ChangesGrouping;
  selectedKey?: RemoteSyncDirtyItemKey | null;
  onSelect?: (key: RemoteSyncDirtyItemKey) => void;
};

export function ChangesList({
  entities,
  grouping = "location",
  selectedKey = null,
  onSelect,
}: ChangesListProps) {
  const selection = { selectedKey, onSelect };

  return (
    <Box>
      {grouping === "location"
        ? groupChanges(entities).map((group, index) => (
            <Fragment key={group.key}>
              {index > 0 && <Divider />}
              <LocationSection group={group} selection={selection} />
            </Fragment>
          ))
        : groupChangesByEditor(entities).map((group, index) => (
            <Fragment key={group.key}>
              {index > 0 && <Divider />}
              <PersonSection group={group} selection={selection} />
            </Fragment>
          ))}
    </Box>
  );
}

type Selection = {
  selectedKey: RemoteSyncDirtyItemKey | null;
  onSelect?: (key: RemoteSyncDirtyItemKey) => void;
};

type LocationSectionProps = {
  group: ChangesGroup;
  selection: Selection;
};

function LocationSection({ group, selection }: LocationSectionProps) {
  const hasRows = group.collectionEntity != null || group.items.length > 0;

  return (
    <Box p="sm">
      <Group
        px="sm"
        py="xs"
        gap="sm"
        mb={hasRows ? "xs" : 0}
        bg="background_page-secondary"
        bdrs="sm"
        wrap="nowrap"
      >
        <Icon name={group.icon} c="text-secondary" />
        <Text fw="bold" c="text-secondary" truncate>
          {group.path.join(" / ")}
        </Text>
      </Group>
      {hasRows && (
        <NestedList>
          {group.collectionEntity && (
            <EntityRow
              entity={group.collectionEntity}
              selection={selection}
              label={t`Collection settings`}
            />
          )}
          {group.items.map((item) => (
            <ItemSection key={item.key} item={item} selection={selection} />
          ))}
        </NestedList>
      )}
    </Box>
  );
}

type PersonSectionProps = {
  group: EditorGroup;
  selection: Selection;
};

function PersonSection({ group, selection }: PersonSectionProps) {
  const { editor, items } = group;

  return (
    <Box p="sm">
      <Group
        px="sm"
        py="xs"
        gap="sm"
        mb="xs"
        bg="background_page-secondary"
        bdrs="sm"
        wrap="nowrap"
      >
        {editor ? (
          <UserAvatar user={editor} className={S.headerAvatar} />
        ) : (
          <Icon name="person" c="text-secondary" />
        )}
        <Text fw="bold" c="text-secondary" truncate>
          {editor ? getEditorName(editor) : t`No recorded editor`}
        </Text>
        <Text fz="sm" c="text-secondary" ml="auto" style={{ flexShrink: 0 }}>
          {editor
            ? t`${items.length} changed · ${getRelativeTime(editor.last_changed_at)}`
            : t`${items.length} changed`}
        </Text>
      </Group>
      <NestedList>
        {items.map((item) => (
          <EntityRow
            key={`${group.key}-${item.key}`}
            entity={item}
            selection={selection}
          />
        ))}
      </NestedList>
    </Box>
  );
}

type ItemSectionProps = {
  item: ChangesItem;
  selection: Selection;
};

function ItemSection({ item, selection }: ItemSectionProps) {
  return (
    <Box>
      {item.entity ? (
        <EntityRow entity={item.entity} selection={selection} />
      ) : (
        <Group gap="sm" wrap="nowrap" px="sm" py={6}>
          <Icon name="table" c="text-secondary" />
          <Text c="text-secondary" truncate>
            {item.name}
          </Text>
        </Group>
      )}
      {item.children.length > 0 && (
        <NestedList mt="xs">
          {item.children.map((child, index) => (
            <EntityRow
              key={`${child.model}-${child.id}-${index}`}
              entity={child}
              selection={selection}
            />
          ))}
        </NestedList>
      )}
    </Box>
  );
}

type EntityRowProps = {
  entity: RemoteSyncDirtyItem;
  selection: Selection;
  label?: string;
};

function EntityRow({ entity, selection, label }: EntityRowProps) {
  const { selectedKey, onSelect } = selection;
  const isSelected = entity.key === selectedKey;

  const [firstLine, ...otherLines] = entity.summary;

  return (
    <UnstyledButton
      className={cx(S.row, { [S.selected]: isSelected })}
      aria-current={isSelected}
      onClick={() => onSelect?.(entity.key)}
    >
      <Group gap="sm" wrap="nowrap" align="flex-start">
        <Icon
          name={getModelIcon(entity.model)}
          c="text-secondary"
          className={S.rowIcon}
        />
        <Stack gap={2} flex={1} miw={0}>
          <Text truncate>{label ?? entity.name}</Text>
          {firstLine != null && (
            <Group gap={6} wrap="nowrap" miw={0}>
              <SummaryLine line={firstLine} compact />
              {otherLines.length > 0 && (
                <Text fz="sm" c="text-secondary" className={S.more}>
                  {t`+${otherLines.length} more`}
                </Text>
              )}
            </Group>
          )}
        </Stack>
        <EditorAvatars editors={entity.changed_by} />
        <StatusIcon entity={entity} />
      </Group>
    </UnstyledButton>
  );
}

type StatusIconProps = {
  entity: RemoteSyncDirtyItem;
};

function StatusIcon({ entity }: StatusIconProps) {
  return (
    <Icon
      name={getStatusIcon(entity.sync_status)}
      c={getStatusColor(entity.sync_status)}
      aria-label={entity.sync_status}
      style={{ flexShrink: 0 }}
    />
  );
}

type NestedListProps = {
  mt?: StackProps["mt"];
  children: ReactNode;
};

function NestedList({ mt, children }: NestedListProps) {
  return (
    <Stack
      gap={2}
      mt={mt}
      ml="lg"
      pl="xs"
      style={{ borderLeft: "2px solid var(--mb-color-border-neutral)" }}
    >
      {children}
    </Stack>
  );
}
