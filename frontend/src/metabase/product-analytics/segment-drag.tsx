import {
  type Announcements,
  DndContext,
  type DragEndEvent,
  type UniqueIdentifier,
  pointerWithin,
  useDraggable,
  useDroppable,
} from "@dnd-kit/core";
import {
  type ReactNode,
  type RefObject,
  createContext,
  useContext,
  useEffect,
  useId,
  useRef,
} from "react";
import { useLatest } from "react-use";

import { useDndSensors } from "metabase/common/hooks";
import type { SegmentId } from "metabase-types/api";

/** How far the pointer moves before a press becomes a drag, so a click still clicks. */
const DRAG_DISTANCE_PX = 5;

// Drags are mouse and touch only, and the default announcements read out ids.
const SILENT_ANNOUNCEMENTS: Announcements = {
  onDragStart: () => undefined,
  onDragOver: () => undefined,
  onDragEnd: () => undefined,
  onDragCancel: () => undefined,
};
const ACCESSIBILITY = { announcements: SILENT_ANNOUNCEMENTS };

type DropHandler = (segmentId: SegmentId) => void;

type DropHandlers = Map<UniqueIdentifier, RefObject<DropHandler>>;

const DropHandlersContext = createContext<DropHandlers | null>(null);

type SegmentDragProviderProps = {
  children: ReactNode;
};

/**
 * Lets segments be dragged onto drop targets inside it. A drag carries only the
 * segment's id, and the target it lands on decides what the drop does.
 */
export const SegmentDragProvider = ({ children }: SegmentDragProviderProps) => {
  const sensors = useDndSensors({ distance: DRAG_DISTANCE_PX });
  // Targets register here as they mount; nothing renders from it.
  const dropHandlersRef = useRef<DropHandlers>(new Map());

  const handleDragEnd = ({ active, over }: DragEndEvent) => {
    if (over !== null && typeof active.id === "number") {
      dropHandlersRef.current.get(over.id)?.current?.(active.id);
    }
  };

  return (
    <DropHandlersContext.Provider value={dropHandlersRef.current}>
      <DndContext
        sensors={sensors}
        collisionDetection={pointerWithin}
        accessibility={ACCESSIBILITY}
        onDragEnd={handleDragEnd}
      >
        {children}
      </DndContext>
    </DropHandlersContext.Provider>
  );
};

/**
 * Makes an element draggable as the segment. Pass it to `setNodeRef` and
 * spread `listeners` on it. `isDragging` while it's the one in the air.
 */
export const useSegmentDraggable = (segmentId: SegmentId) => {
  const { setNodeRef, listeners, isDragging } = useDraggable({
    id: segmentId,
  });
  return { setNodeRef, listeners, isDragging };
};

type SegmentDropTargetOptions = {
  onDrop: DropHandler;
  /** Takes no drops, and doesn't light up during a drag. */
  disabled?: boolean;
};

/**
 * Makes an element a drop target for segments: pass it to `setNodeRef`.
 * `isDragging` while any segment is in the air, and `isOver` while one is over
 * the element. Outside a `SegmentDragProvider`, it never is.
 */
export const useSegmentDropTarget = ({
  onDrop,
  disabled = false,
}: SegmentDropTargetOptions) => {
  const id = useId();
  const dropHandlers = useContext(DropHandlersContext);
  const onDropRef = useLatest(onDrop);
  const isDisabled = disabled || dropHandlers === null;

  useEffect(() => {
    if (dropHandlers === null || disabled) {
      return;
    }
    dropHandlers.set(id, onDropRef);
    return () => {
      dropHandlers.delete(id);
    };
  }, [dropHandlers, id, onDropRef, disabled]);

  const { setNodeRef, isOver, active } = useDroppable({
    id,
    disabled: isDisabled,
  });
  const isDragging = !isDisabled && active !== null;

  return { setNodeRef, isDragging, isOver: isDragging && isOver };
};
