import type { MouseEvent } from "react";

import { useDispatch } from "metabase/redux";
import { closeNavbar } from "metabase/redux/app";
import { hasModifierKeys } from "metabase/utils/keyboard";

export function useMenuLinkClick() {
  const dispatch = useDispatch();

  return (event: MouseEvent) => {
    if (!hasModifierKeys(event)) {
      dispatch(closeNavbar());
    }
  };
}
