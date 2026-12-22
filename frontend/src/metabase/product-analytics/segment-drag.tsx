import {
  type Active,
  type Announcements,
  DndContext,
  type DragEndEvent,
  type DragStartEvent,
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
  useState,
} from "react";
import { useLatest } from "react-use";

import { useDndSensors } from "metabase/common/hooks";

import { type SegmentItem, getSegmentItemId } from "./segments";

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

type DropHandler = (item: SegmentItem) => void;

type DropHandlers = Map<UniqueIdentifier, RefObject<DropHandler>>;

const DropHandlersContext = createContext<DropHandlers | null>(null);

const DraggedItemContext = createContext<SegmentItem | null>(null);

type SegmentDragData = { segmentItem?: SegmentItem };

/** The item a drag carries, or `null` when it's something else being dragged. */
const getSegmentItem = (active: Active): SegmentItem | null => {
  // dnd-kit doesn't type what a draggable carries. Only `useSegmentDraggable`
  // sets this key, to an item.
  const data = active.data.current as SegmentDragData | undefined;
  return data?.segmentItem ?? null;
};

type SegmentDragProviderProps = {
  children: ReactNode;
};

/**
 * Lets the segments panel's items be dragged onto drop targets inside it. The
 * target an item lands on decides what the drop does.
 */
export const SegmentDragProvider = ({ children }: SegmentDragProviderProps) => {
  const sensors = useDndSensors({ distance: DRAG_DISTANCE_PX });
  // Targets register here as they mount; nothing renders from it.
  const dropHandlersRef = useRef<DropHandlers>(new Map());
  // dnd-kit forgets what a draggable carries when it unmounts.
  const [draggedItem, setDraggedItem] = useState<SegmentItem | null>(null);

  const handleDragStart = ({ active }: DragStartEvent) =>
    setDraggedItem(getSegmentItem(active));

  const handleDragEnd = ({ over }: DragEndEvent) => {
    setDraggedItem(null);
    if (over !== null && draggedItem !== null) {
      dropHandlersRef.current.get(over.id)?.current?.(draggedItem);
    }
  };

  return (
    <DropHandlersContext.Provider value={dropHandlersRef.current}>
      <DndContext
        sensors={sensors}
        collisionDetection={pointerWithin}
        accessibility={ACCESSIBILITY}
        onDragStart={handleDragStart}
        onDragEnd={handleDragEnd}
        onDragCancel={() => setDraggedItem(null)}
      >
        <DraggedItemContext.Provider value={draggedItem}>
          {children}
        </DraggedItemContext.Provider>
      </DndContext>
    </DropHandlersContext.Provider>
  );
};

/** The item in the air, or `null` while there's none. */
export const useDraggedSegmentItem = (): SegmentItem | null =>
  useContext(DraggedItemContext);

/**
 * Makes an element draggable as the item. Pass it to `setNodeRef` and
 * spread `listeners` on it. `isDragging` while it's the one in the air.
 */
export const useSegmentDraggable = (item: SegmentItem) => {
  const { setNodeRef, listeners, isDragging } = useDraggable({
    id: getSegmentItemId(item),
    data: { segmentItem: item } satisfies SegmentDragData,
  });
  return { setNodeRef, listeners, isDragging };
};

type SegmentDropTargetOptions = {
  onDrop: DropHandler;
  /** Takes no drops, and doesn't light up during a drag. */
  disabled?: boolean;
};

/**
 * Makes an element a drop target for the segments panel's items: pass it to
 * `setNodeRef`. `draggedItem` is the one in the air, and `isOver` while it's
 * over the element. Outside a `SegmentDragProvider`, there never is one.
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

  const { setNodeRef, isOver } = useDroppable({ id, disabled: isDisabled });
  const currentItem = useDraggedSegmentItem();
  const draggedItem = isDisabled ? null : currentItem;
  const isDragging = draggedItem !== null;

  return { setNodeRef, draggedItem, isDragging, isOver: isDragging && isOver };
};
