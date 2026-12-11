import { type ReactNode, useEffect, useState } from "react";

export const LOADER_DELAY_MS = 100;

/** Shows its children only once it has been mounted for `LOADER_DELAY_MS`, so a quick load shows no loader. */
export function DelayedContent({ children }: { children: ReactNode }) {
  const [isShown, setIsShown] = useState(false);

  useEffect(() => {
    const timeout = setTimeout(() => setIsShown(true), LOADER_DELAY_MS);
    return () => clearTimeout(timeout);
  }, []);

  return isShown ? children : null;
}
