import { useLocalStorage } from "@mantine/hooks";
import { type PointerEvent, type ReactNode, useRef, useState } from "react";

import {
  FixedSizeIcon,
  Group,
  Portal,
  Tooltip,
  UnstyledButton,
} from "metabase/ui";
import { isObject } from "metabase-types/guards";

import S from "./DefinitionVariantBar.module.css";

/** Viewport coordinates of the ball's top left corner. */
type BallPosition = { x: number; y: number };

/** Where the pointer and the ball were when the ball was pressed. */
type Press = { pointer: BallPosition; ball: BallPosition; isDrag: boolean };

type FloatingBarState = {
  isMinimized: boolean;
  /** Where the ball was last dropped; undefined until it's first moved. */
  ballPosition?: BallPosition;
};

const STORAGE_KEY = "metabase.prototypes.metric-floating-bar";
const DEFAULT_STATE: FloatingBarState = { isMinimized: false };

/** How far the pointer travels before a press on the ball becomes a drag. */
const DRAG_THRESHOLD_PX = 4;

const parseBallPosition = (value: unknown): BallPosition | undefined =>
  isObject(value) && typeof value.x === "number" && typeof value.y === "number"
    ? { x: value.x, y: value.y }
    : undefined;

function parseState(stored: string | undefined): FloatingBarState {
  try {
    const value: unknown = JSON.parse(stored ?? "null");
    return isObject(value)
      ? {
          isMinimized: value.isMinimized === true,
          ballPosition: parseBallPosition(value.ballPosition),
        }
      : DEFAULT_STATE;
  } catch {
    return DEFAULT_STATE;
  }
}

/**
 * The floating bar of every metric prototype page. It minimizes into a ball
 * that can be dragged anywhere, and expands back at the bottom center. All
 * pages share the state, kept in localStorage.
 */
export function FloatingBar({
  isRaised = false,
  children,
}: {
  /** Above the page's own bottom bar. */
  isRaised?: boolean;
  children: ReactNode;
}) {
  const [{ isMinimized, ballPosition }, setState] =
    useLocalStorage<FloatingBarState>({
      key: STORAGE_KEY,
      defaultValue: DEFAULT_STATE,
      getInitialValueInEffect: false,
      deserialize: parseState,
    });

  if (isMinimized) {
    return (
      <MinimizedBall
        isRaised={isRaised}
        position={ballPosition}
        onMoved={(ballPosition) => setState({ isMinimized, ballPosition })}
        onExpand={() => setState({ isMinimized: false, ballPosition })}
      />
    );
  }

  return (
    <Group className={S.controls} data-raised={isRaised} gap="xs" wrap="nowrap">
      {children}
      <Tooltip label="Minimize">
        <UnstyledButton
          className={S.bar}
          p={6}
          aria-label="Minimize prototype controls"
          onClick={() => setState({ isMinimized: true, ballPosition })}
        >
          <FixedSizeIcon name="contract" c="text-secondary" display="block" />
        </UnstyledButton>
      </Tooltip>
    </Group>
  );
}

function MinimizedBall({
  isRaised,
  position,
  onMoved,
  onExpand,
}: {
  isRaised: boolean;
  /** Defaults to the bottom right corner. */
  position: BallPosition | undefined;
  onMoved: (position: BallPosition) => void;
  onExpand: () => void;
}) {
  const pressRef = useRef<Press | null>(null);
  // The browser also fires a click when a drag ends.
  const isClickFromDragRef = useRef(false);
  const [dragPosition, setDragPosition] = useState<BallPosition>();
  const shownPosition = dragPosition ?? position;

  const handlePointerDown = (event: PointerEvent<HTMLButtonElement>) => {
    if (event.button !== 0) {
      return;
    }
    const { left, top } = event.currentTarget.getBoundingClientRect();
    event.currentTarget.setPointerCapture(event.pointerId);
    isClickFromDragRef.current = false;
    pressRef.current = {
      pointer: { x: event.clientX, y: event.clientY },
      ball: { x: left, y: top },
      isDrag: false,
    };
  };

  /** Where the ball is dragged to; undefined while the press isn't a drag. */
  const trackDrag = (event: PointerEvent): BallPosition | undefined => {
    const press = pressRef.current;
    if (!press) {
      return undefined;
    }
    const deltaX = event.clientX - press.pointer.x;
    const deltaY = event.clientY - press.pointer.y;
    press.isDrag ||= Math.hypot(deltaX, deltaY) >= DRAG_THRESHOLD_PX;
    return press.isDrag
      ? { x: press.ball.x + deltaX, y: press.ball.y + deltaY }
      : undefined;
  };

  const handlePointerMove = (event: PointerEvent) =>
    setDragPosition(trackDrag(event));

  const handlePointerUp = (event: PointerEvent) => {
    // Not `dragPosition`: its last update may not have rendered yet.
    const droppedPosition = trackDrag(event);
    if (droppedPosition) {
      isClickFromDragRef.current = true;
      onMoved(droppedPosition);
    }
    endDrag();
  };

  const endDrag = () => {
    pressRef.current = null;
    setDragPosition(undefined);
  };

  const handleClick = () => {
    if (isClickFromDragRef.current) {
      isClickFromDragRef.current = false;
      return;
    }
    onExpand();
  };

  const positionVariables = shownPosition && {
    "--ball-x": `${shownPosition.x}px`,
    "--ball-y": `${shownPosition.y}px`,
  };

  return (
    <Portal>
      <Tooltip label="Show prototype controls" disabled={dragPosition != null}>
        <UnstyledButton
          className={S.ball}
          data-raised={isRaised}
          data-moved={shownPosition != null}
          data-dragging={dragPosition != null}
          style={positionVariables}
          aria-label="Show prototype controls"
          onPointerDown={handlePointerDown}
          onPointerMove={handlePointerMove}
          onPointerUp={handlePointerUp}
          onPointerCancel={endDrag}
          onClick={handleClick}
        >
          <FixedSizeIcon name="expand" c="text-secondary" />
        </UnstyledButton>
      </Tooltip>
    </Portal>
  );
}
