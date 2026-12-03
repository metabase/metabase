import { useDisclosure } from "@mantine/hooks";
import type { PropsWithChildren } from "react";
import { t } from "ttag";

import { useStableClauseKeys } from "metabase/querying/common/use-stable-clause-keys";
import { Group, Popover } from "metabase/ui";

import { AddBadgeListItem } from "../util/BadgeList/AddBadgeListItem";
import { BadgeListItem } from "../util/BadgeList/BadgeListItem";

import { SummarizePicker } from "./SummarizePicker";
import {
  type SDKAggregationItem,
  useSummarizeData,
} from "./use-summarize-data";

const SummarizePopover = ({
  item,
}: PropsWithChildren<{
  item?: SDKAggregationItem;
}>) => {
  const [opened, { close, toggle }] = useDisclosure();

  return (
    <Popover opened={opened} onClose={close}>
      <Popover.Target>
        {item ? (
          <BadgeListItem
            onRemoveItem={() => item.onRemoveAggregation()}
            name={item.displayName}
            onClick={toggle}
          />
        ) : (
          <AddBadgeListItem name={t`Add another summary`} onClick={toggle} />
        )}
      </Popover.Target>
      <Popover.Dropdown>
        <SummarizePicker aggregation={item} onClose={close} />
      </Popover.Dropdown>
    </Popover>
  );
};

/**
 * Interface for adding and managing data summaries (like counts, sums, averages). Displays as a set of badges.
 * Uses question context for summarization functionality.
 *
 * @function
 * @category InteractiveQuestion
 */
export const Summarize = () => {
  const items = useSummarizeData();
  const keys = useStableClauseKeys(items.map(({ aggregation }) => aggregation));

  return (
    <Group>
      {items.map((item, index) => (
        <SummarizePopover item={item} key={keys[index]} />
      ))}
      <SummarizePopover />
    </Group>
  );
};
