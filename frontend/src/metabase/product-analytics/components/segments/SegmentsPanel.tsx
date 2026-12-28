import { DragOverlay, useDndContext } from "@dnd-kit/core";
import { snapCenterToCursor } from "@dnd-kit/modifiers";
import { useState } from "react";
import { c, t } from "ttag";

import { useUpdateSegmentMutation } from "metabase/api";
import {
  canAccessDataStudio,
  getUserCanWriteSegments,
} from "metabase/common/data-studio/selectors";
import { useMetadataToasts } from "metabase/common/hooks";
import { useSelector } from "metabase/redux";
import { Group, Icon, Paper, Stack, Text, TextInput } from "metabase/ui";
import * as Urls from "metabase/urls";
import type * as Lib from "metabase-lib";
import type { Segment, SegmentId, Table } from "metabase-types/api";

import { SidePanel } from "../SidePanel";

import { type SegmentActions, SegmentRow } from "./SegmentRow";

const MAX_WIDTH = 480;

/** How many segments the panel has before it offers a search box. */
const SEARCH_THRESHOLD = 10;

type SegmentsPanelProps = {
  /** The event table, with its segments. */
  table: Table;
  metadataProvider: Lib.MetadataProvider;
  onFilterBySegment: (segmentId: SegmentId) => void;
  onClose: () => void;
};

/**
 * The event table's segments, to drag onto the analysis. Each also filters
 * the analysis from its menu, which links people who manage segments to
 * Data Studio. Its width can be dragged.
 */
export const SegmentsPanel = ({
  table,
  metadataProvider,
  onFilterBySegment,
  onClose,
}: SegmentsPanelProps) => {
  const segments = table.segments ?? [];
  const [searchText, setSearchText] = useState("");
  const isSearchable = segments.length >= SEARCH_THRESHOLD;
  const search = isSearchable ? searchText.trim().toLowerCase() : "";
  const shownSegments = segments.filter((segment) =>
    segment.name.toLowerCase().includes(search),
  );
  const getActions = useSegmentActions(table);

  return (
    <SidePanel
      title={t`Event segments`}
      resizeEdge="right"
      maxWidth={MAX_WIDTH}
      onClose={onClose}
    >
      <Stack
        flex={1}
        mih={0}
        gap="xs"
        px="xl"
        pt="md"
        pb="xl"
        style={{ overflowY: "auto" }}
      >
        {isSearchable && (
          <TextInput
            value={searchText}
            placeholder={t`Search segments…`}
            aria-label={t`Search segments`}
            leftSection={<Icon name="search" />}
            mb="xs"
            onChange={(event) => setSearchText(event.currentTarget.value)}
          />
        )}
        {shownSegments.length > 0 && (
          <Stack role="list" gap="xs">
            {shownSegments.map((segment) => (
              <SegmentRow
                key={segment.id}
                segment={segment}
                metadataProvider={metadataProvider}
                actions={getActions(segment)}
                onFilter={() => onFilterBySegment(segment.id)}
              />
            ))}
          </Stack>
        )}
        {segments.length === 0 && (
          <Text c="text-secondary">
            {c("{0} is a table name")
              .t`No segments defined on ${table.display_name} yet.`}
          </Text>
        )}
        {segments.length > 0 && shownSegments.length === 0 && (
          <Text c="text-secondary">
            {t`No segments match “${searchText.trim()}”.`}
          </Text>
        )}
      </Stack>
      <SegmentDragPreview segments={segments} />
    </SidePanel>
  );
};

/**
 * How to manage each of the table's segments, for people who can write
 * segments and use Data Studio, where segments are managed.
 */
const useSegmentActions = (table: Table) => {
  const isTablePublished = table.collection != null;
  const canWriteSegments = useSelector((state) =>
    getUserCanWriteSegments(state, isTablePublished),
  );
  const hasDataStudioAccess = useSelector(canAccessDataStudio);
  const [updateSegment] = useUpdateSegmentMutation();
  const { sendSuccessToast, sendErrorToast } = useMetadataToasts();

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

  return (segment: Segment): SegmentActions | null =>
    canWriteSegments && hasDataStudioAccess
      ? {
          ...getSegmentDataStudioUrls(table, segment.id),
          onRemove: () => removeSegment(segment),
        }
      : null;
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
};

/** The segment being dragged, centered on the pointer. */
const SegmentDragPreview = ({ segments }: SegmentDragPreviewProps) => {
  const { active } = useDndContext();
  const segment = segments.find(({ id }) => id === active?.id);

  return (
    // As wide as its name, rather than the row, to hide less of the targets.
    <DragOverlay
      dropAnimation={null}
      modifiers={OVERLAY_MODIFIERS}
      style={{ width: "max-content", cursor: "grabbing" }}
    >
      {segment !== undefined && (
        <Paper shadow="md" withBorder radius="md" px="sm" py="xs">
          <Group gap="sm" wrap="nowrap">
            <Icon name="segment" c="core-filter" aria-hidden />
            <Text>{segment.name}</Text>
          </Group>
        </Paper>
      )}
    </DragOverlay>
  );
};
