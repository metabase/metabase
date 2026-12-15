import { useState } from "react";
import { t } from "ttag";

import { Box } from "metabase/ui";
import type * as Lib from "metabase-lib";
import type { AnalysisEvent } from "metabase-lib/analysis";
import type { SegmentId } from "metabase-types/api";

import {
  addSegmentToEvent,
  areEventsEqual,
  getConditionsName,
  getEventQuery,
} from "../../event-definition";
import { useSegmentDropTarget } from "../../segment-drag";
import { getSetupSettingLabelId } from "../SetupSetting";

import { EventDefinitionEditor } from "./EventDefinitionEditor";
import { EventDefinitionSummary } from "./EventDefinitionSummary";

type EventDefinitionWidgetProps = {
  /** The setting's key. */
  id: string;
  value: AnalysisEvent | null;
  onChange: (value: AnalysisEvent | null) => void;
  /** The event table's query, which the event's conditions filter. */
  tableQuery: Lib.Query;
  /** What having no event means. */
  emptyLabel: string;
};

const getEventName = (tableQuery: Lib.Query, event: AnalysisEvent) =>
  event.name ?? getConditionsName(getEventQuery(tableQuery, event));

/**
 * An event definition setting: a summary that expands into an editor. It's a
 * group named by the setting's title. A segment dropped on the summary becomes
 * the event, or one more of its conditions.
 */
export const EventDefinitionWidget = ({
  id,
  value,
  onChange,
  tableQuery,
  emptyLabel,
}: EventDefinitionWidgetProps) => {
  // The value the editor opened on. Editing ends when the value changes some
  // other way, like browser back, rather than keep a draft of the old one.
  const [editing, setEditing] = useState<{
    value: AnalysisEvent | null;
  } | null>(null);
  const isEditing =
    editing !== null && areEventsEqual(tableQuery, editing.value, value);

  const handleSubmit = (newEvent: AnalysisEvent) => {
    onChange(newEvent);
    setEditing(null);
  };

  const handleSegmentDrop = (segmentId: SegmentId) => {
    const newEvent = addSegmentToEvent(tableQuery, value, segmentId);
    if (newEvent !== null) {
      onChange(newEvent);
    }
  };
  const segmentDrop = useSegmentDropTarget({
    onDrop: handleSegmentDrop,
    disabled: isEditing,
  });

  return (
    <Box role="group" aria-labelledby={getSetupSettingLabelId(id)}>
      {isEditing ? (
        <EventDefinitionEditor
          value={value}
          tableQuery={tableQuery}
          onCancel={() => setEditing(null)}
          onSubmit={handleSubmit}
        />
      ) : (
        <EventDefinitionSummary
          ref={segmentDrop.setNodeRef}
          name={value !== null ? getEventName(tableQuery, value) : null}
          placeholder={emptyLabel}
          drop={
            segmentDrop.isDragging
              ? {
                  isOver: segmentDrop.isOver,
                  label:
                    value === null
                      ? t`Drop to use this segment`
                      : t`Drop to add a condition`,
                }
              : undefined
          }
          onEdit={() => setEditing({ value })}
          onRemove={value !== null ? () => onChange(null) : undefined}
        />
      )}
    </Box>
  );
};
