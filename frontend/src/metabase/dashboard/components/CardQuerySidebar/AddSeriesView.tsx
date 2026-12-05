import { useMemo, useState } from "react";
import { t } from "ttag";

import { useSearchQuery } from "metabase/api";
import { useDebouncedValue } from "metabase/common/hooks/use-debounced-value";
import { useDispatch } from "metabase/redux";
import {
  Box,
  Center,
  Icon,
  Loader,
  Text,
  TextInput,
  UnstyledButton,
} from "metabase/ui";
import type {
  DashCardId,
  IconName,
  SearchModel,
  SearchResult,
} from "metabase-types/api";

import { type SeriesColors, SeriesWell } from "./CardSeriesEditor";
import S from "./CardSeriesEditor.module.css";
import { addCardSeries } from "./actions";
import { getQuestionVirtualTableId } from "./adhoc-card";
import type { CardDraft } from "./card-draft";

const SEARCH_DEBOUNCE_MS = 300;
// Search ranks metrics and questions before tables, so a small limit leaves
// out most tables. All of them fit in this one.
const RESULT_LIMIT = 500;

const MODELS = [
  "metric",
  "table",
  "dataset",
  "card",
] as const satisfies readonly SearchModel[];

const MODEL_ICONS: Record<(typeof MODELS)[number], IconName> = {
  metric: "metric",
  table: "table",
  dataset: "model",
  card: "table2",
};

const isSeriesModel = (model: SearchModel): model is (typeof MODELS)[number] =>
  MODELS.some((seriesModel) => seriesModel === model);

/** The heading a result is listed under: its database for a table, else where it's saved. */
function getGroupName(item: SearchResult) {
  if (item.model === "table") {
    return item.database_name ?? t`Tables`;
  }
  return item.dashboard?.name ?? item.collection?.name ?? t`Our analytics`;
}

function groupResults(items: SearchResult[]) {
  const groups = new Map<string, SearchResult[]>();
  items.forEach((item) => {
    const name = getGroupName(item);
    groups.set(name, [...(groups.get(name) ?? []), item]);
  });
  return [...groups.entries()];
}

/**
 * PROTOTYPE: the "Add series" state of the panel, the one entry point for a new series. It shows
 * the series the card has, then everything that can become one. A metric is added as it is, a
 * table or a model starts as a count of its rows, and a question is linked. Clicking adds
 * straight away, so several can be added before "Done".
 */
export function AddSeriesView({
  dashcardId,
  draft,
  colors,
  onChange,
}: {
  dashcardId: DashCardId;
  draft: CardDraft;
  colors: SeriesColors;
  onChange: (draft: CardDraft) => void;
}) {
  const dispatch = useDispatch();
  const [searchText, setSearchText] = useState("");
  const debouncedText = useDebouncedValue(searchText, SEARCH_DEBOUNCE_MS);
  const { data, isFetching } = useSearchQuery({
    q: debouncedText.trim() || undefined,
    models: [...MODELS],
    context: "entity-picker",
    limit: RESULT_LIMIT,
  });
  const groups = useMemo(() => groupResults(data?.data ?? []), [data]);

  const handlePick = (item: SearchResult) => {
    if (typeof item.id !== "number") {
      return;
    }
    const sourceId =
      item.model === "table" ? item.id : getQuestionVirtualTableId(item.id);
    dispatch(addCardSeries({ dashcardId, draft, sourceId }));
  };

  return (
    <Box className={S.Section}>
      <Text className={S.SectionLabel}>{t`Series`}</Text>
      <SeriesWell draft={draft} colors={colors} onChange={onChange} />
      <TextInput
        autoFocus
        aria-label={t`Add series`}
        placeholder={t`Add series`}
        value={searchText}
        onChange={(event) => setSearchText(event.currentTarget.value)}
      />
      {isFetching && data == null && (
        <Center p="xl">
          <Loader />
        </Center>
      )}
      {data != null && groups.length === 0 && (
        <Text c="text-secondary" p="sm">{t`Nothing found`}</Text>
      )}
      <Box data-testid="series-results">
        {groups.map(([name, items]) => (
          <Box key={name}>
            <Text className={S.ResultGroup}>{name}</Text>
            {items.map((item) => (
              <UnstyledButton
                key={`${item.model}-${item.id}`}
                className={S.Result}
                onClick={() => handlePick(item)}
              >
                <Icon
                  name={
                    isSeriesModel(item.model)
                      ? MODEL_ICONS[item.model]
                      : "table2"
                  }
                  c="text-secondary"
                />
                <Text truncate>{item.name}</Text>
              </UnstyledButton>
            ))}
          </Box>
        ))}
      </Box>
    </Box>
  );
}
