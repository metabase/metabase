import { useCallback } from "react";
import { t } from "ttag";

import { useDispatch } from "metabase/redux";
import { addUndo } from "metabase/redux/undo";
import { getSubpathSafeUrl } from "metabase/urls";

export function useCopyDetailLink(path: string) {
  const dispatch = useDispatch();

  return useCallback(async () => {
    await navigator.clipboard.writeText(
      `${window.location.origin}${getSubpathSafeUrl(path)}`,
    );
    dispatch(addUndo({ message: t`Link copied to clipboard` }));
  }, [dispatch, path]);
}
