import { t } from "ttag";

import { Icon, Menu } from "metabase/ui";
import type * as Lib from "metabase-lib";

import { type EventName, addEventNameFilter } from "../../event-names";
import type { SegmentItem } from "../../segments";

import { SegmentConditions } from "./SegmentConditions";
import { FilterMenuItem, SegmentItemRow } from "./SegmentItemRow";

type EventNameRowProps = {
  eventName: EventName;
  /** The event table's query, without filters. */
  eventQuery: Lib.Query;
  /** The query's event name column. */
  column: Lib.ColumnMetadata;
  onFilter: (item: SegmentItem) => void;
  /** Saves the query as a segment with this name. `null` for people who can't. */
  onSave: ((name: string, query: Lib.Query) => void) | null;
};

/** An event name, used like a segment. Its details are its condition. */
export const EventNameRow = ({
  eventName: { value, label },
  eventQuery,
  column,
  onFilter,
  onSave,
}: EventNameRowProps) => {
  const item: SegmentItem = { type: "event-name", column, value };
  const getQuery = () => addEventNameFilter(eventQuery, column, value);

  return (
    <SegmentItemRow
      item={item}
      name={label}
      isSuggested
      menuLabel={t`Event actions`}
      menuItems={
        <>
          <FilterMenuItem onClick={() => onFilter(item)}>
            {t`Filter by this event`}
          </FilterMenuItem>
          {onSave !== null && (
            <Menu.Item
              leftSection={<Icon name="segment" />}
              onClick={() => onSave(label, getQuery())}
            >
              {t`Save as segment`}
            </Menu.Item>
          )}
        </>
      }
      renderDetails={() => <SegmentConditions query={getQuery()} />}
    />
  );
};
