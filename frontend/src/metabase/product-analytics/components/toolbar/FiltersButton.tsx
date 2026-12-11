import { useDisclosure } from "@mantine/hooks";
import { msgid, ngettext, t } from "ttag";

import { Badge, Button, Icon, Tooltip } from "metabase/ui";
import * as Lib from "metabase-lib";
import type { SegmentId } from "metabase-types/api";

import { addSegmentFilter } from "../../base-query";
import { useSegmentDropTarget } from "../../segment-drag";
import { AddFilterPopover } from "../AddFilterPopover";
import D from "../SegmentDropTarget.module.css";

const STAGE_INDEX = -1;

type FiltersButtonProps = {
  /** The query the filters are on. Undefined until it's known. */
  query: Lib.Query | undefined;
  isExpanded: boolean;
  onToggle: () => void;
  onAdd: (query: Lib.Query) => void;
};

const getLabel = (count: number) =>
  count > 0
    ? ngettext(msgid`${count} filter`, `${count} filters`, count)
    : t`Filters`;

/**
 * Opens the filter picker while there are no filters. Once there are, it shows
 * and hides the filter row, with a badge for how many there are. While the row
 * is hidden, a segment dropped on the button filters by the segment.
 */
export const FiltersButton = ({
  query,
  isExpanded,
  onToggle,
  onAdd,
}: FiltersButtonProps) => {
  const [isPickerOpened, { close: closePicker, toggle: togglePicker }] =
    useDisclosure(false);
  const count =
    query !== undefined ? Lib.filters(query, STAGE_INDEX).length : 0;
  const hasFilters = count > 0;

  const handleSegmentDrop = (segmentId: SegmentId) => {
    const newQuery =
      query !== undefined ? addSegmentFilter(query, segmentId) : null;
    if (newQuery !== null) {
      onAdd(newQuery);
    }
  };
  const segmentDrop = useSegmentDropTarget({
    onDrop: handleSegmentDrop,
    // The filter row takes drops while it shows.
    disabled: query === undefined || (hasFilters && isExpanded),
  });

  return (
    <AddFilterPopover
      query={query}
      isOpened={isPickerOpened}
      onChange={onAdd}
      onClose={closePicker}
    >
      <Tooltip
        label={t`Filters`}
        disabled={isPickerOpened || segmentDrop.isDragging}
      >
        <Button
          ref={segmentDrop.setNodeRef}
          className={D.target}
          variant="default"
          px="sm"
          data-drop-active={segmentDrop.isDragging}
          data-drop-over={segmentDrop.isOver}
          aria-label={getLabel(count)}
          aria-pressed={hasFilters ? isExpanded : undefined}
          disabled={query === undefined}
          leftSection={<Icon name="filter" />}
          rightSection={
            hasFilters && (
              <Badge
                size="xs"
                variant="filled"
                color="neutral"
                bg={isExpanded ? "core-filter-strong" : undefined}
                c={isExpanded ? "text-primary-inverse" : undefined}
                // Without a label, the button drops the gap between sections.
                style={{
                  cursor: "inherit",
                  marginInlineStart: "var(--mb-button-section-gap)",
                }}
                data-testid="filters-count"
              >
                {count}
              </Badge>
            )
          }
          onClick={hasFilters ? onToggle : togglePicker}
        />
      </Tooltip>
    </AddFilterPopover>
  );
};
