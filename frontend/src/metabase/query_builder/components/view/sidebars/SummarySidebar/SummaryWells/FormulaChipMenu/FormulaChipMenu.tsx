import type { ReactElement } from "react";
import { t } from "ttag";

import { Icon, Menu } from "metabase/ui";

type FormulaChipMenuProps = {
  isOpened: boolean;
  /** Moves the focus to the first item when the menu opens. */
  isFirstItemFocused: boolean;
  /** The chip that the menu opens from. It must accept a ref. */
  children: ReactElement;
  onClose: () => void;
  onEditFormula: () => void;
  /** Hides the "Rename" item when absent. */
  onRename?: () => void;
};

/**
 * Menu of a formula chip, with "Edit formula" and "Rename".
 * The caller opens it. The menu only reports close requests: Escape, a click outside, or a picked item.
 */
export function FormulaChipMenu({
  isOpened,
  isFirstItemFocused,
  children,
  onClose,
  onEditFormula,
  onRename,
}: FormulaChipMenuProps) {
  const handleChange = (nextOpened: boolean) => {
    if (!nextOpened) {
      onClose();
    }
  };

  return (
    <Menu
      opened={isOpened}
      position="bottom-start"
      withInitialFocusPlaceholder={!isFirstItemFocused}
      onChange={handleChange}
    >
      <Menu.Target>{children}</Menu.Target>
      <Menu.Dropdown>
        <Menu.Item
          leftSection={<Icon name="function" size={12} />}
          data-autofocus={isFirstItemFocused || undefined}
          onClick={onEditFormula}
        >
          {t`Edit formula`}
        </Menu.Item>
        {onRename && (
          <Menu.Item
            leftSection={<Icon name="rename" size={12} />}
            onClick={onRename}
          >
            {t`Rename`}
          </Menu.Item>
        )}
      </Menu.Dropdown>
    </Menu>
  );
}
