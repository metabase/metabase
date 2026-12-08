import { type ReactNode, useState } from "react";
import { t } from "ttag";

import { PrototypeIcon, type PrototypeIconName } from "metabase/prototype";
import {
  Box,
  Center,
  Loader,
  Popover,
  ScrollArea,
  UnstyledButton,
} from "metabase/ui";

import S from "./PickerMenu.module.css";

export type PickerItem = {
  key: string;
  label: string;
  icon: PrototypeIconName;
};

/** A run of items; a line separates it from the next one */
export type PickerSection = { key: string; items: PickerItem[] };

type PickerMenuProps = {
  sections: PickerSection[];
  selectedKey?: string | null;
  isLoading?: boolean;
  onPick: (key: string) => void;
};

const ICON_SIZE = 16;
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
}: PickerMenuProps) {
  const [searchText, setSearchText] = useState("");
  const needle = searchText.trim().toLowerCase();
  const visibleSections = sections
    .map((section) => ({
      ...section,
      items: section.items.filter((item) =>
        item.label.toLowerCase().includes(needle),
      ),
    }))
    .filter((section) => section.items.length > 0);

  return (
    <Box data-testid="card-picker-menu">
      <Box
        component="input"
        className={S.Search}
        autoFocus
        aria-label={t`Search`}
        placeholder={t`Search`}
        value={searchText}
        onChange={(event) => setSearchText(event.currentTarget.value)}
      />
      <ScrollArea.Autosize mah={LIST_MAX_HEIGHT}>
        <Box role="listbox">
          {isLoading && (
            <Center p="lg">
              <Loader size="sm" />
            </Center>
          )}
          {!isLoading && visibleSections.length === 0 && (
            <Box className={S.Empty}>{t`Nothing found`}</Box>
          )}
          {visibleSections.map((section) => (
            <Box key={section.key} className={S.Section}>
              {section.items.map((item) => (
                <UnstyledButton
                  key={item.key}
                  className={S.Item}
                  role="option"
                  aria-selected={item.key === selectedKey}
                  onClick={() => onPick(item.key)}
                >
                  <PrototypeIcon name={item.icon} size={ICON_SIZE} />
                  <Box component="span" className={S.ItemLabel}>
                    {item.label}
                  </Box>
                </UnstyledButton>
              ))}
            </Box>
          ))}
        </Box>
      </ScrollArea.Autosize>
    </Box>
  );
}

/**
 * A [[PickerMenu]] that opens under `children`, as wide as it. A pick closes it. `offset` is the
 * space between the two; a negative one puts the menu over what opened it.
 */
export function PickerPopover({
  isOpen,
  offset,
  children,
  onOpenChange,
  onPick,
  ...menuProps
}: PickerMenuProps & {
  isOpen: boolean;
  offset: number;
  children: ReactNode;
  onOpenChange: (isOpen: boolean) => void;
}) {
  return (
    <Popover
      opened={isOpen}
      position="bottom-start"
      width="target"
      offset={offset}
      onChange={onOpenChange}
    >
      <Popover.Target>
        {/* the box is what the menu is placed against: it takes the target's ref and props */}
        <Box>{children}</Box>
      </Popover.Target>
      <Popover.Dropdown>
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
