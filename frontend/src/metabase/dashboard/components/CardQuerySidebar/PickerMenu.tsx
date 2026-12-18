import { type ReactNode, useState } from "react";
import { t } from "ttag";

import { PrototypeIcon, type PrototypeIconName } from "metabase/prototype";
import {
  Box,
  Center,
  Icon,
  Loader,
  Popover,
  ScrollArea,
  UnstyledButton,
} from "metabase/ui";
import type { IconName } from "metabase-types/api";

import S from "./PickerMenu.module.css";

export type PickerItem = {
  key: string;
  label: string;
  /**
   * The title that the item is listed under, with the other items of the same group: for a
   * column, the table it comes from
   */
  group?: string;
  /** The item's group goes before the others, e.g. the columns of the table that is measured */
  isInFirstGroup?: boolean;
  icon: PrototypeIconName;
  /** One of the app's icons, shown in place of `icon` when there is no new icon for the item */
  appIcon?: IconName;
  /** The item can be opened, to pick something inside it: see `renderDetails` */
  hasDetails?: boolean;
};

/** A run of items; a line separates it from the next one */
export type PickerSection = { key: string; items: PickerItem[] };

type PickerMenuProps = {
  sections: PickerSection[];
  selectedKey?: string | null;
  isLoading?: boolean;
  onPick: (key: string) => void;
  /** The second step of the menu: what is inside the item that was opened */
  renderDetails?: (item: PickerItem, onBack: () => void) => ReactNode;
  /** An item with details is only a step: a click anywhere on it opens it, and picks nothing */
  opensDetailsOnClick?: boolean;
  /** A short list that needs no search field */
  hasSearch?: boolean;
};

/** Items listed together under a title; the items without a group have none */
type ItemGroup = { title: string | undefined; items: PickerItem[] };

/**
 * The items by group, each group where its first item was. The groups marked as first go before
 * the others.
 */
function groupItems(items: PickerItem[]): ItemGroup[] {
  const groups = new Map<string | undefined, PickerItem[]>();
  const sorted = [
    ...items.filter((item) => item.isInFirstGroup),
    ...items.filter((item) => !item.isInFirstGroup),
  ];
  sorted.forEach((item) => {
    const group = groups.get(item.group);
    if (group == null) {
      groups.set(item.group, [item]);
    } else {
      group.push(item);
    }
  });
  return [...groups].map(([title, items]) => ({ title, items }));
}

function GroupTitle({ group }: { group: ItemGroup }) {
  return group.title == null ? null : (
    <Box className={S.GroupTitle} role="presentation">
      {group.title}
    </Box>
  );
}

const ICON_SIZE = 16;
const SMALL_ICON_SIZE = 12;
// taller than this, the list scrolls
const LIST_MAX_HEIGHT = "min(25.5rem, 50vh)";

/**
 * PROTOTYPE: the searchable menu of the card panel: a search field, then the things to pick from.
 * Figma: "Replace the visualizer", nodes 151:21685, 151:22225 and 151:23333.
 */
function PickerMenu({
  sections,
  selectedKey,
  isLoading = false,
  onPick,
  renderDetails,
  opensDetailsOnClick = false,
  hasSearch = true,
}: PickerMenuProps) {
  const [searchText, setSearchText] = useState("");
  const [openedItem, setOpenedItem] = useState<PickerItem | null>(null);
  if (openedItem != null && renderDetails != null) {
    return (
      <Box data-testid="card-picker-menu">
        {renderDetails(openedItem, () => setOpenedItem(null))}
      </Box>
    );
  }

  const needle = searchText.trim().toLowerCase();
  const visibleSections = sections
    .map((section) => ({
      ...section,
      items: section.items.filter((item) =>
        `${item.label} ${item.group ?? ""}`.toLowerCase().includes(needle),
      ),
    }))
    .filter((section) => section.items.length > 0);

  return (
    <Box data-testid="card-picker-menu">
      {hasSearch && (
        <Box
          component="input"
          className={S.Search}
          autoFocus
          aria-label={t`Search`}
          placeholder={t`Search`}
          value={searchText}
          onChange={(event) => setSearchText(event.currentTarget.value)}
        />
      )}
      <ScrollArea.Autosize mah={LIST_MAX_HEIGHT} scrollbars="y">
        <Box role="listbox">
          {isLoading && (
            <Center p="lg">
              <Loader size="sm" />
            </Center>
          )}
          {!isLoading && visibleSections.length === 0 && (
            <Box className={S.Empty}>{t`Nothing found`}</Box>
          )}
          {visibleSections.flatMap((section) =>
            groupItems(section.items).map((group) => (
              <Box
                key={`${section.key}:${group.title ?? ""}`}
                className={S.Section}
                role="group"
                aria-label={group.title}
              >
                <GroupTitle group={group} />
                {group.items.map((item) => (
                  <Box key={item.key} className={S.ItemRow}>
                    <UnstyledButton
                      className={S.Item}
                      role="option"
                      aria-selected={item.key === selectedKey}
                      onClick={() =>
                        opensDetailsOnClick && item.hasDetails
                          ? setOpenedItem(item)
                          : onPick(item.key)
                      }
                    >
                      <ItemIcon item={item} />
                      <Box component="span" className={S.ItemLabel}>
                        {item.label}
                      </Box>
                      {opensDetailsOnClick && item.hasDetails && (
                        <PrototypeIcon
                          className={S.ItemChevron}
                          name="chevronright_small"
                          size={SMALL_ICON_SIZE}
                        />
                      )}
                    </UnstyledButton>
                    {item.hasDetails &&
                      renderDetails != null &&
                      !opensDetailsOnClick && (
                        <UnstyledButton
                          className={S.OpenButton}
                          aria-label={t`Show what is in ${item.label}`}
                          onClick={() => setOpenedItem(item)}
                        >
                          <PrototypeIcon
                            name="chevronright_small"
                            size={SMALL_ICON_SIZE}
                          />
                        </UnstyledButton>
                      )}
                  </Box>
                ))}
              </Box>
            )),
          )}
        </Box>
      </ScrollArea.Autosize>
    </Box>
  );
}

function ItemIcon({ item }: { item: PickerItem }) {
  return item.appIcon != null ? (
    <Icon
      className={S.ItemIcon}
      name={item.appIcon}
      size={ICON_SIZE}
      c="text-secondary"
      aria-hidden
    />
  ) : (
    <PrototypeIcon className={S.ItemIcon} name={item.icon} size={ICON_SIZE} />
  );
}

/**
 * The second step of a [[PickerMenu]]: the name of the item that was opened, with a way back,
 * then the things to pick inside it.
 */
export function PickerDetails({
  title,
  items,
  isLoading,
  emptyMessage,
  onBack,
  onPick,
}: {
  title: string;
  items: PickerItem[];
  isLoading: boolean;
  emptyMessage: string;
  onBack: () => void;
  onPick: (key: string) => void;
}) {
  return (
    <>
      <UnstyledButton
        className={S.Back}
        autoFocus
        aria-label={t`Back`}
        onClick={onBack}
      >
        <PrototypeIcon
          className={S.BackIcon}
          name="chevronright_small"
          size={SMALL_ICON_SIZE}
        />
        <Box component="span" className={S.ItemLabel}>
          {title}
        </Box>
      </UnstyledButton>
      <ScrollArea.Autosize mah={LIST_MAX_HEIGHT} scrollbars="y">
        <Box role="listbox" aria-label={title}>
          {isLoading && (
            <Center p="lg">
              <Loader size="sm" />
            </Center>
          )}
          {!isLoading && items.length === 0 && (
            <Box className={S.Empty}>{emptyMessage}</Box>
          )}
          {groupItems(items).map((group) => (
            <Box
              key={group.title ?? ""}
              className={S.Section}
              role="group"
              aria-label={group.title}
            >
              <GroupTitle group={group} />
              {group.items.map((item) => (
                <UnstyledButton
                  key={item.key}
                  className={S.Item}
                  role="option"
                  aria-selected={false}
                  onClick={() => onPick(item.key)}
                >
                  <ItemIcon item={item} />
                  <Box component="span" className={S.ItemLabel}>
                    {item.label}
                  </Box>
                </UnstyledButton>
              ))}
            </Box>
          ))}
        </Box>
      </ScrollArea.Autosize>
    </>
  );
}

const PICKER_MIN_WIDTH = 280;

/**
 * A [[PickerMenu]] that opens under `children`, as wide as it. A pick closes it. `offset` is the
 * space between the two; a negative one puts the menu over what opened it.
 */
export function PickerPopover({
  isOpen,
  offset,
  width = "target",
  children,
  onOpenChange,
  onPick,
  ...menuProps
}: PickerMenuProps & {
  isOpen: boolean;
  offset: number;
  /** As wide as what opens it by default; a small button gives a width of its own */
  width?: "target" | number;
  children: ReactNode;
  onOpenChange: (isOpen: boolean) => void;
}) {
  return (
    <Popover
      opened={isOpen}
      position="bottom-start"
      width={width}
      offset={offset}
      onChange={onOpenChange}
    >
      <Popover.Target>
        {/* the box is what the menu is placed against: it takes the target's ref and props */}
        <Box>{children}</Box>
      </Popover.Target>
      {/* never narrower than this, even when it opens from a small button */}
      <Popover.Dropdown miw={PICKER_MIN_WIDTH}>
        <PickerMenu
          {...menuProps}
          onPick={(key) => {
            onOpenChange(false);
            onPick(key);
          }}
        />
      </Popover.Dropdown>
    </Popover>
  );
}
