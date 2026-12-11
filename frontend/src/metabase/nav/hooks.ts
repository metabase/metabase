import { useCallback } from "react";

import { useDispatch } from "metabase/redux";
import { closeNavbar } from "metabase/redux/app";
import { isSmallScreen } from "metabase/utils/dom";

export function useCloseNavbarOnSmallScreen() {
  const dispatch = useDispatch();

  return useCallback(() => {
    if (isSmallScreen()) {
      dispatch(closeNavbar());
    }
  }, [dispatch]);
}
