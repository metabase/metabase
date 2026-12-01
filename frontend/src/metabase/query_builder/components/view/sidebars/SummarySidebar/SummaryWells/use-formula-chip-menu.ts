import { type MouseEvent, useState } from "react";

import { isNotNull } from "metabase/utils/types";

type FormulaChipMenuState = {
  isOpened: boolean;
  /** True when the keyboard opened the menu, so its first item takes the focus. */
  isOpenedWithKeyboard: boolean;
};

const CLOSED_STATE: FormulaChipMenuState = {
  isOpened: false,
  isOpenedWithKeyboard: false,
};

/**
 * Open state of a formula chip's menu. Only a click on the chip itself opens it.
 * Clicks on the chip's own buttons and fields are ignored.
 */
export function useFormulaChipMenu(isEnabled: boolean) {
  const [state, setState] = useState(CLOSED_STATE);

  const openMenu = (isOpenedWithKeyboard: boolean) => {
    setState({ isOpened: true, isOpenedWithKeyboard });
  };

  const closeMenu = () => setState(CLOSED_STATE);

  const handleClick = (event: MouseEvent<HTMLElement>) => {
    const { target, currentTarget } = event;
    // clicks in the chip's menus bubble here too, through their portals
    const isOnChip =
      target instanceof Element && currentTarget.contains(target);
    const control = isOnChip ? target.closest("button, input") : null;
    const isOnChipControl =
      isNotNull(control) && currentTarget.contains(control);

    if (isOnChip && !isOnChipControl) {
      // keyboard driven
      openMenu(event.detail === 0);
    }
  };

  return {
    ...state,
    openMenu,
    closeMenu,
    handleClick: isEnabled ? handleClick : undefined,
  };
}
