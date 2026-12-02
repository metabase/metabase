/* oxlint-disable boundaries/element-types, metabase/enforce-module-public-api --
   PROTOTYPE: the summarize wells live inside the query builder for now. To ship this, they'd move
   somewhere both the query builder and the dashboard can import from. */
import {
  DndContext,
  type DragEndEvent,
  DragOverlay,
  type DragStartEvent,
  PointerSensor,
  pointerWithin,
  useSensor,
} from "@dnd-kit/core";
import { useMemo, useState } from "react";
import { createPortal } from "react-dom";

import {
  FormulaBarSlotProvider,
  FormulaBarSlotTarget,
} from "metabase/query_builder/components/view/FormulaBar";
import SummaryS from "metabase/query_builder/components/view/SummarySidebar/SummarySidebar.module.css";
import { SummaryWells } from "metabase/query_builder/components/view/SummarySidebar/SummaryWells";
import type { SummarySession } from "metabase/query_builder/components/view/SummarySidebar/summary-session";
import {
  SUMMARY_WELL_IDS,
  type SummaryDefinition,
  type SummaryDragItem,
  type SummaryWellId,
} from "metabase/query_builder/components/view/SummarySidebar/types";
import {
  buildSummaryQuery,
  dropOnWell,
  getItemLabels,
  isSummaryDragItem,
} from "metabase/query_builder/components/view/SummarySidebar/utils";
import { Box } from "metabase/ui";

import S from "./CardQuerySidebar.module.css";

function getDropWellId(data: unknown): SummaryWellId | null {
  if (typeof data !== "object" || data == null || !("wellId" in data)) {
    return null;
  }
  return SUMMARY_WELL_IDS.find((wellId) => wellId === data.wellId) ?? null;
}

type CardSummaryEditorProps = {
  session: SummarySession;
  onChange: (session: SummarySession) => void;
};

/**
 * PROTOTYPE: the summarize sidebar's wells without its field list. Each well lists its fields in a
 * popover as soon as it has focus, and every change goes straight to the card.
 */
export function CardSummaryEditor({
  session,
  onChange,
}: CardSummaryEditorProps) {
  const { base, definition } = session;
  const summaryQuery = useMemo(
    () => buildSummaryQuery(base, definition),
    [base, definition],
  );
  const itemLabels = useMemo(
    () => getItemLabels(base, definition, summaryQuery),
    [base, definition, summaryQuery],
  );
  const handleChange = (nextDefinition: SummaryDefinition) =>
    onChange({ ...session, definition: nextDefinition });

  const pointerSensor = useSensor(PointerSensor, {
    activationConstraint: { distance: 5 },
  });
  const [draggedItem, setDraggedItem] = useState<SummaryDragItem | null>(null);

  const handleDragStart = ({ active }: DragStartEvent) => {
    const data: unknown = active.data.current;
    setDraggedItem(isSummaryDragItem(data) ? data : null);
  };

  const handleDragEnd = ({ over }: DragEndEvent) => {
    const wellId = getDropWellId(over?.data.current);
    if (draggedItem != null && wellId != null) {
      handleChange(dropOnWell(base, definition, draggedItem, wellId));
    }
    setDraggedItem(null);
  };

  return (
    <FormulaBarSlotProvider>
      <DndContext
        sensors={[pointerSensor]}
        collisionDetection={pointerWithin}
        onDragStart={handleDragStart}
        onDragEnd={handleDragEnd}
        onDragCancel={() => setDraggedItem(null)}
      >
        <Box className={S.Wells}>
          {/* a formula typed after "=" opens here until the formula well replaces it */}
          <FormulaBarSlotTarget className={S.FormulaBar} />
          <SummaryWells
            base={base}
            definition={definition}
            summaryQuery={summaryQuery}
            itemLabels={itemLabels}
            draggedItem={draggedItem}
            onChange={handleChange}
            showsFieldsOnFocus
          />
        </Box>
        {createPortal(
          <DragOverlay dropAnimation={null}>
            {draggedItem && (
              <Box className={SummaryS.dragPreview}>{draggedItem.label}</Box>
            )}
          </DragOverlay>,
          document.body,
        )}
      </DndContext>
    </FormulaBarSlotProvider>
  );
}
