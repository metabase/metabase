import { DragOverlay } from "@dnd-kit/core";
import { snapCenterToCursor } from "@dnd-kit/modifiers";
import { type ReactNode, useMemo, useState } from "react";
import { match } from "ts-pattern";
import { c, t } from "ttag";

import {
  useCreateSegmentMutation,
  useUpdateSegmentMutation,
} from "metabase/api";
import { VirtualizedList } from "metabase/common/components/VirtualizedList";
import {
  canAccessDataStudio,
  getUserCanWriteSegments,
} from "metabase/common/data-studio/selectors";
import { useMetadataToasts } from "metabase/common/hooks";
import { useSelector } from "metabase/redux";
import {
  Box,
  type BoxProps,
  Center,
  Group,
  Icon,
  Loader,
  Paper,
  Stack,
  Text,
  TextInput,
} from "metabase/ui";
import * as Urls from "metabase/urls";
import * as Lib from "metabase-lib";
import type { Segment, SegmentId, Table } from "metabase-types/api";

import {
  type EventName,
  type EventNames,
  getQueryEventNames,
  toSearchText,
} from "../../event-names";
import { useDraggedSegmentItem } from "../../segment-drag";
import type { SegmentItem } from "../../segments";
import { useEventNameSearch } from "../../use-event-names";
import { SidePanel } from "../SidePanel";

import { EventNameRow } from "./EventNameRow";
import { SegmentItemIcon } from "./SegmentItemRow";
import { type SegmentActions, SegmentRow } from "./SegmentRow";

const MAX_WIDTH = 480;

/** A collapsed row with the gap below it. */
const ROW_HEIGHT_PX = 44;

/** The space below the last row. */
const LIST_END_PX = 16;

/** How many segments and event names the panel has before it offers a search box. */
const SEARCH_THRESHOLD = 10;

const NO_SEGMENTS: Segment[] = [];

type SegmentsPanelProps = {
  /** The event table, with its segments. */
  table: Table;
  /** `null` when the event table has no event name column. */
  eventNames: EventNames | null;
  metadataProvider: Lib.MetadataProvider;
  onFilter: (item: SegmentItem) => void;
  onClose: () => void;
};

/**
 * The event table's segments, then its event names, to drag onto the analysis.
 * An event name that a segment already stands for is left out. Each also
 * filters the analysis from its menu. There, people who manage segments can
 * save an event name as one, and open a segment in Data Studio. The panel's
 * width can be dragged.
 */
export const SegmentsPanel = ({
  table,
  eventNames,
  metadataProvider,
  onFilter,
  onClose,
}: SegmentsPanelProps) => {
  const segments = table.segments ?? NO_SEGMENTS;
  const [searchText, setSearchText] = useState("");
  const { foundNames, isSearching, isError } = useEventNameSearch(
    eventNames,
    searchText,
  );
  const suggestedNames = useMemo(
    () =>
      eventNames !== null
        ? omitSegmentEventNames(
            [...eventNames.names, ...foundNames],
            eventNames.column,
            segments,
            metadataProvider,
          )
        : [],
    [eventNames, foundNames, segments, metadataProvider],
  );
  const isLoading = eventNames?.isLoading ?? false;
  const shouldSearchOnServer = eventNames?.shouldSearchOnServer ?? false;
  const itemCount = segments.length + suggestedNames.length;
  const isSearchable = itemCount >= SEARCH_THRESHOLD || shouldSearchOnServer;
  const search = isSearchable ? toSearchText(searchText) : "";
  const matchesSearch = (text: string) => toSearchText(text).includes(search);
  const shownSegments = segments.filter(({ name }) => matchesSearch(name));
  const shownNames = suggestedNames.filter(
    ({ value, label }) => matchesSearch(label) || matchesSearch(value),
  );
  const shownCount = shownSegments.length + shownNames.length;
  const { getActions, onSave } = useSegmentActions(table);

  return (
    <SidePanel
      title={t`Event segments`}
      resizeEdge="right"
      maxWidth={MAX_WIDTH}
      onClose={onClose}
    >
      <Stack flex={1} mih={0} gap="sm" pt="md">
        {isSearchable && (
          <TextInput
            value={searchText}
            placeholder={t`Search segments…`}
            aria-label={t`Search segments`}
            leftSection={<Icon name="search" />}
            rightSection={isSearching ? <Loader size="xs" /> : undefined}
            mx="xl"
            onChange={(event) => setSearchText(event.currentTarget.value)}
          />
        )}
        {shownCount > 0 && (
          <Box flex={1} mih={0}>
            <VirtualizedList
              Wrapper={ItemList}
              estimatedItemSize={ROW_HEIGHT_PX}
              extraPadding={LIST_END_PX}
            >
              {[
                ...shownSegments.map((segment) => (
                  <RowSpacing key={`segment-${segment.id}`}>
                    <SegmentRow
                      segment={segment}
                      metadataProvider={metadataProvider}
                      actions={getActions(segment)}
                      onFilter={onFilter}
                    />
                  </RowSpacing>
                )),
                ...(eventNames !== null
                  ? shownNames.map((eventName) => (
                      <RowSpacing key={`event-name-${eventName.value}`}>
                        <EventNameRow
                          eventName={eventName}
                          eventQuery={eventNames.eventQuery}
                          column={eventNames.column}
                          onFilter={onFilter}
                          onSave={onSave}
                        />
                      </RowSpacing>
                    ))
                  : []),
              ]}
            </VirtualizedList>
          </Box>
        )}
        {isLoading && (
          <Center pb="xl">
            <Loader size="sm" />
          </Center>
        )}
        {itemCount === 0 && !isLoading && !shouldSearchOnServer && (
          <Text c="text-secondary" px="xl" pb="xl">
            {c("{0} is a table name")
              .t`No segments defined on ${table.display_name} yet.`}
          </Text>
        )}
        {search !== "" && shownCount === 0 && !isLoading && !isSearching && (
          <Text c="text-secondary" px="xl" pb="xl">
            {isError
              ? t`An error occurred.`
              : t`No results for “${searchText.trim()}”`}
          </Text>
        )}
      </Stack>
      <SegmentDragPreview segments={segments} eventNames={suggestedNames} />
    </SidePanel>
  );
};

/** The one event name that's all the segment filters by, or `null`. */
const getSegmentEventName = (
  segment: Segment,
  eventNameColumn: Lib.ColumnMetadata,
  metadataProvider: Lib.MetadataProvider,
): string | null => {
  try {
    const query = Lib.fromJsQuery(metadataProvider, segment.definition);
    const names = getQueryEventNames(query, eventNameColumn);
    return names?.length === 1 ? names[0] : null;
  } catch {
    // One unreadable segment shouldn't take down the panel.
    return null;
  }
};

/** The event names without the ones that a segment already stands for. */
const omitSegmentEventNames = (
  names: EventName[],
  eventNameColumn: Lib.ColumnMetadata,
  segments: Segment[],
  metadataProvider: Lib.MetadataProvider,
): EventName[] => {
  const segmentNames = new Set(
    segments.map((segment) =>
      getSegmentEventName(segment, eventNameColumn, metadataProvider),
    ),
  );
  return names.filter(({ value }) => !segmentNames.has(value));
};

const ItemList = (props: BoxProps) => <Box role="list" {...props} />;

// Padding, as the virtualized list doesn't measure margins.
const RowSpacing = ({ children }: { children: ReactNode }) => (
  <Box px="xl" pb="xs">
    {children}
  </Box>
);

/**
 * How to manage each of the table's segments and save new ones, for people who
 * can write segments and use Data Studio, where segments are managed.
 */
const useSegmentActions = (table: Table) => {
  const isTablePublished = table.collection != null;
  const canWriteSegments = useSelector((state) =>
    getUserCanWriteSegments(state, isTablePublished),
  );
  const hasDataStudioAccess = useSelector(canAccessDataStudio);
  const canManageSegments = canWriteSegments && hasDataStudioAccess;
  const [createSegment] = useCreateSegmentMutation();
  const [updateSegment] = useUpdateSegmentMutation();
  const { sendSuccessToast, sendErrorToast } = useMetadataToasts();

  const saveSegment = async (name: string, query: Lib.Query) => {
    try {
      await createSegment({
        name,
        definition: Lib.toJsQuery(query),
      }).unwrap();
      sendSuccessToast(t`Segment created`);
    } catch {
      sendErrorToast(t`Failed to create segment`);
    }
  };

  const removeSegment = async (segment: Segment) => {
    try {
      await updateSegment({
        id: segment.id,
        archived: true,
        revision_message: t`Removed from product analysis`,
      }).unwrap();
      sendSuccessToast(t`Segment removed`);
    } catch {
      sendErrorToast(t`Failed to remove segment`);
    }
  };

  return {
    getActions: (segment: Segment): SegmentActions | null =>
      canManageSegments
        ? {
            ...getSegmentDataStudioUrls(table, segment.id),
            onRemove: () => removeSegment(segment),
          }
        : null,
    onSave: canManageSegments ? saveSegment : null,
  };
};

const getSegmentDataStudioUrls = (
  table: Table,
  segmentId: SegmentId,
): Pick<SegmentActions, "editUrl" | "revisionsUrl"> => {
  const params = {
    databaseId: table.db_id,
    schemaName: table.schema,
    tableId: table.id,
    segmentId,
  };
  return {
    editUrl: Urls.dataStudioDataModelSegment(params),
    revisionsUrl: Urls.dataStudioDataModelSegmentRevisions(params),
  };
};

const OVERLAY_MODIFIERS = [snapCenterToCursor];

type SegmentDragPreviewProps = {
  segments: Segment[];
  eventNames: EventName[];
};

/** The segment or event name being dragged, centered on the pointer. */
const SegmentDragPreview = ({
  segments,
  eventNames,
}: SegmentDragPreviewProps) => {
  const item = useDraggedSegmentItem();
  const name = match(item)
    .with(null, () => undefined)
    .with(
      { type: "segment" },
      ({ segmentId }) => segments.find(({ id }) => id === segmentId)?.name,
    )
    .with(
      { type: "event-name" },
      ({ value }) => eventNames.find((name) => name.value === value)?.label,
    )
    .exhaustive();

  return (
    // As wide as its name, rather than the row, to hide less of the targets.
    <DragOverlay
      dropAnimation={null}
      modifiers={OVERLAY_MODIFIERS}
      style={{ width: "max-content", cursor: "grabbing" }}
    >
      {name !== undefined && (
        <Paper shadow="md" withBorder radius="md" px="sm" py="xs">
          <Group gap="sm" wrap="nowrap">
            <SegmentItemIcon isSuggested={item?.type === "event-name"} />
            <Text>{name}</Text>
          </Group>
        </Paper>
      )}
    </DragOverlay>
  );
};
