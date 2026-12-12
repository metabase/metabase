import { useState } from "react";

type Options = {
  initialPath: string | undefined;
  path: string | undefined;
};

/**
 * Returns the path `DataApp` shows. That is `path` when set, otherwise the first `initialPath`.
 * When the host switches from `path` to `initialPath`, the app stays on the last `path`.
 * Returns `undefined` when neither has been set.
 */
export const useDataAppPath = ({
  initialPath,
  path,
}: Options): string | undefined => {
  const [lastShownPath, setLastShownPath] = useState(path ?? initialPath);
  const shownPath = path ?? lastShownPath;

  if (shownPath !== lastShownPath) {
    setLastShownPath(shownPath);
  }

  return shownPath;
};
