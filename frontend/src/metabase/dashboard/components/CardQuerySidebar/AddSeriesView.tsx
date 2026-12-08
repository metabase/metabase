import { useMemo, useState } from "react";
import { t } from "ttag";

import { useSearchQuery } from "metabase/api";
import { useDebouncedValue } from "metabase/common/hooks/use-debounced-value";
import { useDispatch } from "metabase/redux";
import {
  Box,
  Button,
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

// in the order the list shows them: what is measured first, then what to
// measure on, then the questions
const MODELS = [
  "metric",
  "measure",
  "table",
  "dataset",
  "card",
] as const satisfies readonly SearchModel[];

const MODEL_ICONS: Record<(typeof MODELS)[number], IconName> = {
  metric: "metric",
  measure: "ruler",
  table: "table",
  dataset: "model",
  card: "table2",
};

const isSeriesModel = (model: SearchModel): model is (typeof MODELS)[number] =>
  MODELS.some((seriesModel) => seriesModel === model);

/** The heading a result is listed under: its kind, and its database for a table. */
function getGroupName(item: SearchResult) {
  switch (item.model) {
    case "metric":
      return t`Metrics`;
    case "measure":
      return t`Measures`;
    case "table":
      return item.database_name ?? t`Tables`;
    case "dataset":
      return t`Models`;
    default:
      return t`Questions`;
  }
}

const getModelOrder = (item: SearchResult) => {
  const index = MODELS.findIndex((model) => model === item.model);
  return index < 0 ? MODELS.length : index;
};

/** The results by kind in the order of [[MODELS]], each kind sorted by name. */
function groupResults(items: SearchResult[]) {
  const sorted = [...items].sort(
    (a, b) =>
      getModelOrder(a) - getModelOrder(b) ||
      (a.database_name ?? "").localeCompare(b.database_name ?? "") ||
      a.name.localeCompare(b.name),
  );
  const groups = new Map<string, SearchResult[]>();
  sorted.forEach((item) => {
    const name = getGroupName(item);
    groups.set(name, [...(groups.get(name) ?? []), item]);
  });
  return [...groups.entries()];
}

/**
 * PROTOTYPE: the "Add series" state of the panel, the one entry point for a new series. It shows
 * the series the card has, then everything that can become one. A metric or a measure is added
 * as it is, a table or a model starts as a count of its rows, and a question is linked. Clicking adds
 * straight away, so several can be added before "Done".
 */
export function AddSeriesView({
  dashcardId,
  draft,
  colors,
  onChange,
  onEditQuery,
  onNewQuery,
}: {
  dashcardId: DashCardId;
  draft: CardDraft;
  colors: SeriesColors;
  onChange: (draft: CardDraft) => void;
  onEditQuery: (seriesId: string) => void;
  /** Starts a series from a new query in the notebook */
  onNewQuery: () => void;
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
    if (item.model === "measure") {
      dispatch(
        addCardSeries({
          dashcardId,
          draft,
          sourceId: item.table_id,
          measureId: item.id,
        }),
      );
      return;
    }
    const sourceId =
      item.model === "table" ? item.id : getQuestionVirtualTableId(item.id);
    dispatch(addCardSeries({ dashcardId, draft, sourceId }));
  };

  return (
    <Box className={S.Section}>
      <Text className={S.SectionLabel}>{t`Series`}</Text>
      <SeriesWell
        draft={draft}
        colors={colors}
        onChange={onChange}
        onEditQuery={onEditQuery}
      />
      <Button
        variant="default"
        leftSection={<Icon name="notebook" />}
        onClick={onNewQuery}
      >{t`New query`}</Button>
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
