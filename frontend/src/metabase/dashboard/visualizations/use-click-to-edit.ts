import { type MouseEvent, useRef } from "react";

// How far the pointer can move between press and release for a click
const CLICK_DISTANCE = 4;

/**
 * PROTOTYPE: a heading or text card that isn't being edited moves when it is dragged, as other
 * cards do, and starts editing when it is clicked. A drag that ends on the card isn't a click.
 */
export function useClickToEdit(onEdit: () => void) {
  const pressedAtRef = useRef<{ x: number; y: number } | null>(null);
  return {
    onMouseDown: (event: MouseEvent) => {
      pressedAtRef.current = { x: event.clientX, y: event.clientY };
    },
    onClick: (event: MouseEvent) => {
      const pressedAt = pressedAtRef.current;
      pressedAtRef.current = null;
      if (
        pressedAt == null ||
        Math.hypot(event.clientX - pressedAt.x, event.clientY - pressedAt.y) <
          CLICK_DISTANCE
      ) {
        onEdit();
      }
    },
  };
}
