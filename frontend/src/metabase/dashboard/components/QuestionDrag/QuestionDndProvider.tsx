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
import { EDITOR_SERIES_DROP_ID } from "metabase/visualizer/components/VisualizationEditor/editor-series-drop";
import { getIconForVisualizationType } from "metabase/viz-core";

import { useIsCardBuilder } from "../DashboardMode";

import S from "./QuestionDrag.module.css";
import { type DraggedQuestion, getDraggedQuestion } from "./types";

const DRAG_ACTIVATION_DISTANCE_PX = 5;

// The editor's Series section can lie over the cards (in the floating
// editors), and a card lies over the grid. The top one wins.
const getCollisionRank = ({ id }: { id: string | number }) =>
  id === EDITOR_SERIES_DROP_ID ? 2 : String(id).startsWith("dashcard:") ? 1 : 0;

const collisionDetection: CollisionDetection = (args) =>
  pointerWithin(args).sort((a, b) => getCollisionRank(b) - getCollisionRank(a));

/**
 * PROTOTYPE: lets questions from the "Add questions" sidebar be dragged onto
 * the dashboard grid and its cards. It holds both, so they share one drag.
 * The grid handles the drop (see QuestionGridDropZone).
 */
export function QuestionDndProvider({ children }: { children: ReactNode }) {
  const sensors = useDndSensors({ distance: DRAG_ACTIVATION_DISTANCE_PX });
  const [question, setQuestion] = useState<DraggedQuestion | null>(null);

  return (
    <DndContext
      sensors={sensors}
      collisionDetection={collisionDetection}
      onDragStart={({ active }: DragStartEvent) =>
        setQuestion(getDraggedQuestion(active.data.current))
      }
      onDragEnd={() => setQuestion(null)}
      onDragCancel={() => setQuestion(null)}
    >
      {children}
      {/* in the body, so the sidebar's clipping doesn't cut the preview off */}
      {createPortal(
        <DragOverlay dropAnimation={null}>
          {question && <DragPreview question={question} />}
        </DragOverlay>,
        document.body,
      )}
    </DndContext>
  );
}

function DragPreview({ question }: { question: DraggedQuestion }) {
  const isCardBuilder = useIsCardBuilder();
  const iconName = question.isMetric
    ? "metric"
    : getIconForVisualizationType(question.display).name;
  if (!isCardBuilder) {
    return (
      <Box className={S.dragPreview}>
        <Icon name={iconName} />
        {question.name}
      </Box>
    );
  }
  // PROTOTYPE: in "Card builder", the list item itself, lifted
  const prototypeIconName = getPrototypeIconName(iconName);
  return (
    <Box className={S.dragPreviewItem}>
      {prototypeIconName ? (
        <PrototypeIcon name={prototypeIconName} />
      ) : (
        <Icon name={iconName} c="text-secondary" />
      )}
      <span className={S.dragPreviewLabel}>{question.name}</span>
      <Icon name="grabber" className={S.grabber} />
    </Box>
  );
}
