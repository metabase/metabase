import { useKBar } from "kbar";
import { type PropsWithChildren, useCallback, useRef } from "react";

import { ShortcutBlockerContext } from "metabase/ui/hooks/use-block-shortcuts";

export function PaletteShortcutProvider({ children }: PropsWithChildren) {
  const { query } = useKBar();
  const activeBlockerCount = useRef(0);
  const registerShortcutBlocker = useCallback(() => {
    activeBlockerCount.current += 1;
    if (activeBlockerCount.current === 1) {
      query.disable(true);
    }
    return function unregisterShortcutBlocker() {
      activeBlockerCount.current -= 1;
      if (activeBlockerCount.current === 0) {
        query.disable(false);
      }
    };
  }, [query]);

  return (
    <ShortcutBlockerContext.Provider value={registerShortcutBlocker}>
      {children}
    </ShortcutBlockerContext.Provider>
  );
}
