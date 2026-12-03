import { t } from "ttag";

import {
  AggregationPicker,
  type AggregationPickerProps,
} from "metabase/querying/common/components/AggregationPicker";
import { useStableClauseKeys } from "metabase/querying/common/use-stable-clause-keys";
import * as Lib from "metabase-lib";

import { useSdkQuestionContext } from "../../../context";
import { BadgeList, type BadgeListProps } from "../../util/BadgeList";
import {
  type SDKAggregationItem,
  useSummarizeData,
} from "../use-summarize-data";

export const SummarizePicker = ({
  className,
  aggregation,
  ...aggregationPickerProps
}: {
  aggregation?: SDKAggregationItem;
} & Pick<AggregationPickerProps, "className" | "onClose" | "onBack">) => {
  const {
    question,
    updateAndNormalizeQuestion,
    lastVisibleStageIndex: stageIndex,
  } = useSdkQuestionContext();

  if (!question) {
    return null;
  }

  const query = question.query();
  const onQueryChange = (newQuery: Lib.Query) => {
    updateAndNormalizeQuestion(question.setQuery(newQuery), { run: true });
  };

  return (
    <AggregationPicker
      className={className}
      query={query}
      stageIndex={stageIndex}
      clause={aggregation?.aggregation}
      clauseIndex={aggregation?.aggregationIndex}
      operators={
        aggregation?.operators ??
        Lib.availableAggregationOperators(query, stageIndex)
      }
      onQueryChange={onQueryChange}
      onBack={aggregationPickerProps.onBack}
      onClose={aggregationPickerProps.onClose}
    />
  );
};

export const SummarizeBadgeList = ({
  onSelectItem,
  onAddItem,
  onRemoveItem,
}: Pick<
  BadgeListProps<SDKAggregationItem>,
  "onRemoveItem" | "onAddItem" | "onSelectItem"
>) => {
  const aggregationItems = useSummarizeData();
  const keys = useStableClauseKeys(
    aggregationItems.map(({ aggregation }) => aggregation),
  );

  return (
    <BadgeList
      items={aggregationItems.map((item, index) => ({
        id: keys[index],
        item,
        name: item.displayName,
      }))}
      addButtonLabel={t`Add grouping`}
      onSelectItem={onSelectItem}
      onAddItem={onAddItem}
      onRemoveItem={onRemoveItem}
    />
  );
};
