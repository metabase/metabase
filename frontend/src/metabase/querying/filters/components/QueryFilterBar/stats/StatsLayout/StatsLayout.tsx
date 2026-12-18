import { type ReactNode, useLayoutEffect, useRef, useState } from "react";

import { Box } from "metabase/ui";

import S from "./StatsLayout.module.css";

const WIDTH_WITH_PANEL_REM = 34;

type StatsLayoutProps = {
  wantsPanel: boolean;
  children: (isPanelOpen: boolean) => ReactNode;
};

const hasRoomForPanel = (root: HTMLElement) => {
  const { fontSize } = getComputedStyle(document.documentElement);
  const widthWithPanel = WIDTH_WITH_PANEL_REM * parseFloat(fontSize);
  const { left } = root.getBoundingClientRect();
  return left + widthWithPanel <= document.documentElement.clientWidth;
};

/**
 * A value picker that widens to the right for a stats panel once stats arrive.
 * Children get `--stats-main-width` and `--stats-panel-width`. `isPanelOpen`
 * is false when the panel does not fit.
 */
export const StatsLayout = ({ wantsPanel, children }: StatsLayoutProps) => {
  const rootRef = useRef<HTMLDivElement>(null);
  const [hasRoom, setHasRoom] = useState(true);
  const isPanelOpen = wantsPanel && hasRoom;

  useLayoutEffect(() => {
    if (wantsPanel && rootRef.current) {
      setHasRoom(hasRoomForPanel(rootRef.current));
    }
  }, [wantsPanel]);

  return (
    <Box
      ref={rootRef}
      className={S.root}
      data-stats-panel={isPanelOpen || undefined}
    >
      {children(isPanelOpen)}
    </Box>
  );
};
