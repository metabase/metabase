import { useState } from "react";
import { match } from "ts-pattern";
import { t } from "ttag";

import { Box } from "metabase/ui";
import type * as Lib from "metabase-lib";
import type { AnalysisEvent } from "metabase-lib/analysis";

import {
  addEventConditions,
  addSegmentItemToEvent,
  areEventsEqual,
  getConditionsName,
} from "../../event-definition";
import type { EventNames } from "../../event-names";
import { useSegmentDropTarget } from "../../segment-drag";
import type { SegmentItem } from "../../segments";
import { getSetupSettingLabelId } from "../SetupSetting";

import { EventDefinitionEditor } from "./EventDefinitionEditor";
import { EventDefinitionSummary } from "./EventDefinitionSummary";

type EventDefinitionWidgetProps = {
  /** The setting's key. */
  id: string;
  value: AnalysisEvent | null;
  onChange: (value: AnalysisEvent | null) => void;
  /** The event table's query, which the event's conditions filter. */
  eventQuery: Lib.Query;
  eventNames: EventNames | null;
  /** What having no event means. */
  emptyLabel: string;
};

const getEventName = (
  eventQuery: Lib.Query,
  eventNames: EventNames | null,
  event: AnalysisEvent,
) =>
  event.name ??
  getConditionsName(addEventConditions(eventQuery, event), eventNames);

const getDropLabel = (item: SegmentItem, value: AnalysisEvent | null) =>
  match(item.type)
    .with("segment", () =>
      value === null ? t`Drop to use this segment` : t`Drop to add a condition`,
    )
    .with("event-name", () =>
      value === null ? t`Drop to use this event` : t`Drop to add this event`,
    )
    .exhaustive();

/**
 * An event definition setting: a summary that expands into an editor. It's a
 * group named by the setting's title. A segment or event name dropped on the
 * summary becomes the event, or is added to its conditions.
 */
export const EventDefinitionWidget = ({
  id,
  value,
  onChange,
  eventQuery,
  eventNames,
  emptyLabel,
}: EventDefinitionWidgetProps) => {
  // The value the editor opened on. Editing ends when the value changes some
  // other way, like browser back, rather than keep a draft of the old one.
  const [editing, setEditing] = useState<{
    value: AnalysisEvent | null;
  } | null>(null);
  const isEditing =
    editing !== null && areEventsEqual(eventQuery, editing.value, value);

  const handleSubmit = (newEvent: AnalysisEvent) => {
    onChange(newEvent);
    setEditing(null);
  };

  const handleSegmentDrop = (item: SegmentItem) => {
    const newEvent = addSegmentItemToEvent(eventQuery, value, item);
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
          eventQuery={eventQuery}
          eventNames={eventNames}
          onCancel={() => setEditing(null)}
          onSubmit={handleSubmit}
        />
      ) : (
        <EventDefinitionSummary
          ref={segmentDrop.setNodeRef}
          name={
            value !== null ? getEventName(eventQuery, eventNames, value) : null
          }
          placeholder={emptyLabel}
          drop={
            segmentDrop.draggedItem !== null
              ? {
                  isOver: segmentDrop.isOver,
                  label: getDropLabel(segmentDrop.draggedItem, value),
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
