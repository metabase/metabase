import {
  type PointerEvent,
  type ReactNode,
  useEffect,
  useRef,
  useState,
} from "react";
import { createPortal } from "react-dom";

import { Box, Text } from "metabase/ui";
import type { DashCardId } from "metabase-types/api";

import S from "./InspectorEditor.module.css";

const PANEL_WIDTH = 420;
const PANEL_MAX_HEIGHT = 680;
// The space between the panel and the edges of the screen when it opens.
const PANEL_MARGIN = 16;
// The panel opens below the app bar and the dashboard's edit bar.
const PANEL_TOP = 112;
// How much of the panel always stays on the screen, so it can be dragged back.
const MIN_VISIBLE = 48;

type Point = { x: number; y: number };

function getDashcardElement(dashcardId: DashCardId) {
  return document.querySelector<HTMLElement>(
    `[data-dashcard-id="${dashcardId}"]`,
  );
}

function clamp(value: number, min: number, max: number) {
  return Math.min(Math.max(value, min), max);
}

// The panel opens on the side of the screen the card is not on, so it doesn't
// cover the chart it edits.
function getInitialPosition(card: HTMLElement | null): Point {
  const rect = card?.getBoundingClientRect();
  const isCardOnTheLeft =
    rect == null || rect.left + rect.width / 2 < window.innerWidth / 2;
  return {
    x: isCardOnTheLeft
      ? window.innerWidth - PANEL_WIDTH - PANEL_MARGIN
      : PANEL_MARGIN,
    y: PANEL_TOP,
  };
}

/**
 * PROTOTYPE: shows the settings in a floating panel that can be dragged by its
 * header. The dashboard stays visible and in place, and the card being edited
 * shows the chart with the unsaved changes.
 */
export function InspectorEditor({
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
  const [position, setPosition] = useState(() => getInitialPosition(card));
  const [viewportHeight, setViewportHeight] = useState(window.innerHeight);
  const [isDragging, setIsDragging] = useState(false);
  // where the pointer grabbed the panel, relative to the panel's top-left corner
  const grabOffsetRef = useRef<Point | null>(null);

  useEffect(() => {
    const handleResize = () => setViewportHeight(window.innerHeight);
    window.addEventListener("resize", handleResize);
    return () => window.removeEventListener("resize", handleResize);
  }, []);

  const handlePointerDown = (event: PointerEvent<HTMLDivElement>) => {
    const isOnControl =
      event.target instanceof Element &&
      event.target.closest("button, input, a, [role='button']") != null;
    if (event.button !== 0 || isOnControl) {
      return;
    }
    grabOffsetRef.current = {
      x: event.clientX - position.x,
      y: event.clientY - position.y,
    };
    event.currentTarget.setPointerCapture(event.pointerId);
    setIsDragging(true);
  };

  const handlePointerMove = (event: PointerEvent<HTMLDivElement>) => {
    const grabOffset = grabOffsetRef.current;
    if (!grabOffset) {
      return;
    }
    setPosition({
      x: clamp(
        event.clientX - grabOffset.x,
        MIN_VISIBLE - PANEL_WIDTH,
        window.innerWidth - MIN_VISIBLE,
      ),
      y: clamp(
        event.clientY - grabOffset.y,
        0,
        window.innerHeight - MIN_VISIBLE,
      ),
    });
  };

  const handlePointerUp = () => {
    grabOffsetRef.current = null;
    setIsDragging(false);
  };

  return (
    <>
      {card &&
        createPortal(
          <Box className={S.Preview} data-testid="inspector-editor-preview">
            {title && (
              <Text className={S.PreviewTitle} fw="bold" truncate>
                {title}
              </Text>
            )}
            <Box className={S.PreviewBody}>{chart}</Box>
          </Box>,
          card,
        )}
      {createPortal(
        <Box
          className={S.Panel}
          data-testid="inspector-editor-panel"
          style={{
            left: position.x,
            top: position.y,
            width: PANEL_WIDTH,
            height: Math.min(
              PANEL_MAX_HEIGHT,
              viewportHeight - PANEL_TOP - PANEL_MARGIN,
            ),
          }}
        >
          <Box
            className={S.DragHandle}
            data-dragging={isDragging}
            onPointerDown={handlePointerDown}
            onPointerMove={handlePointerMove}
            onPointerUp={handlePointerUp}
            onPointerCancel={handlePointerUp}
          >
            {header}
          </Box>
          {panel}
        </Box>,
        document.body,
      )}
    </>
  );
}
