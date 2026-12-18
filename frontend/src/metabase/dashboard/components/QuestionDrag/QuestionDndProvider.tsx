import {
  type CollisionDetection,
  DndContext,
  DragOverlay,
  type DragStartEvent,
  pointerWithin,
} from "@dnd-kit/core";
import { type ReactNode, useState } from "react";
import { createPortal } from "react-dom";

import { useDndSensors } from "metabase/common/hooks";
import { PrototypeIcon, getPrototypeIconName } from "metabase/prototype";
import { Box, Icon } from "metabase/ui";
import { getIconForVisualizationType } from "metabase/viz-core";

import { PendingDropProvider } from "./PendingDrop";
import S from "./QuestionDrag.module.css";
import { type DraggedItem, getDraggedItem } from "./types";

const DRAG_ACTIVATION_DISTANCE_PX = 5;

// A card lies over the grid. The card wins.
const getCollisionRank = ({ id }: { id: string | number }) =>
  String(id).startsWith("dashcard:") ? 1 : 0;

const collisionDetection: CollisionDetection = (args) =>
  pointerWithin(args).sort((a, b) => getCollisionRank(b) - getCollisionRank(a));

/**
 * PROTOTYPE: lets questions and measures from the "Add" side panel be dragged onto
 * the dashboard grid and its cards. It holds both, so they share one drag.
 * The grid handles the drop (see QuestionGridDropZone).
 */
export function QuestionDndProvider({ children }: { children: ReactNode }) {
  const sensors = useDndSensors({ distance: DRAG_ACTIVATION_DISTANCE_PX });
  const [item, setItem] = useState<DraggedItem | null>(null);

  return (
    <DndContext
      sensors={sensors}
      collisionDetection={collisionDetection}
      onDragStart={({ active }: DragStartEvent) =>
        setItem(getDraggedItem(active.data.current))
      }
      onDragEnd={() => setItem(null)}
      onDragCancel={() => setItem(null)}
    >
      <PendingDropProvider>{children}</PendingDropProvider>
      {/* in the body, so the sidebar's clipping doesn't cut the preview off */}
      {createPortal(
        <DragOverlay dropAnimation={null}>
          {item && <DragPreview item={item} />}
        </DragOverlay>,
        document.body,
      )}
    </DndContext>
  );
}

function DragPreview({ item }: { item: DraggedItem }) {
  if (item.kind === "question-part") {
    return (
      <Box className={S.dragPreviewItem}>
        <PrototypeIcon name={item.icon} />
        <span className={S.dragPreviewLabel}>{item.name}</span>
        <Icon name="grabber" className={S.grabber} />
      </Box>
    );
  }
  // a measure has only a new icon; a question has the app's, or the new one for it
  const iconName =
    item.kind === "measure"
      ? null
      : item.isMetric
        ? "metric"
        : getIconForVisualizationType(item.display).name;
  const prototypeIconName =
    iconName == null ? "measure" : getPrototypeIconName(iconName);
  // the list item itself, lifted
  return (
    <Box className={S.dragPreviewItem}>
      {prototypeIconName && <PrototypeIcon name={prototypeIconName} />}
      {!prototypeIconName && iconName && (
        <Icon name={iconName} c="text-secondary" />
      )}
      <span className={S.dragPreviewLabel}>{item.name}</span>
      <Icon name="grabber" className={S.grabber} />
    </Box>
  );
}
