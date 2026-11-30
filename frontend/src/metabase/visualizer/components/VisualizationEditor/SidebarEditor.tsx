import { type ReactNode, useEffect, useState } from "react";
import { createPortal } from "react-dom";

import { Box, Text } from "metabase/ui";
import type { DashCardId } from "metabase-types/api";

import S from "./SidebarEditor.module.css";

const SIDEBAR_WIDTH = 420;
// The place in the dashboard's layout where the sidebar docks, to the right of
// the cards. It is rendered by the dashboard (Dashboard.tsx).
export const SIDEBAR_SLOT_ID = "visualization-editor-sidebar-slot";
// The dashboard's cards move when the sidebar opens, with a transition. Wait
// for them before scrolling to the card.
const SCROLL_DELAY = 350;

function getDashcardElement(dashcardId: DashCardId) {
  return document.querySelector<HTMLElement>(
    `[data-dashcard-id="${dashcardId}"]`,
  );
}

/**
 * PROTOTYPE: shows the settings in a panel docked to the right side of the
 * dashboard. The dashboard gets narrower to make room, and the card being
 * edited shows the chart with the unsaved changes.
 */
export function SidebarEditor({
  dashcardId,
  title,
  chart,
  panel,
  header,
}: {
  dashcardId: DashCardId;
  title: string | undefined;
  chart: ReactNode;
  panel: ReactNode;
  header: ReactNode;
}) {
  const [card] = useState(() => getDashcardElement(dashcardId));
  const [slot] = useState(() => document.getElementById(SIDEBAR_SLOT_ID));

  // The dashboard is narrower with the sidebar open, so the card may have
  // moved out of view.
  useEffect(() => {
    const timeout = setTimeout(
      () => card?.scrollIntoView({ block: "nearest", behavior: "smooth" }),
      SCROLL_DELAY,
    );
    return () => clearTimeout(timeout);
  }, [card]);

  return (
    <>
      {card &&
        createPortal(
          <Box className={S.Preview} data-testid="sidebar-editor-preview">
            {title && (
              <Text className={S.PreviewTitle} fw="bold" truncate>
                {title}
              </Text>
            )}
            <Box className={S.PreviewBody}>{chart}</Box>
          </Box>,
          card,
        )}
      {slot &&
        createPortal(
          <Box
            className={S.Sidebar}
            w={SIDEBAR_WIDTH}
            data-testid="sidebar-editor-panel"
          >
            {header}
            {panel}
          </Box>,
          slot,
        )}
    </>
  );
}
