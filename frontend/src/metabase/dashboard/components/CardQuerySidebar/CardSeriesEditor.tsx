/* oxlint-disable boundaries/element-types, metabase/enforce-module-public-api --
   PROTOTYPE: the summarize wells live inside the query builder for now. To ship this, they'd move
   somewhere both the query builder and the dashboard can import from. */
import { useState } from "react";
import { t } from "ttag";

import {
  getColumnOperatorOptions,
  getItemKey,
} from "metabase/query_builder/components/view/SummarySidebar/utils";
import { useDispatch } from "metabase/redux";
import {
  ActionIcon,
  Box,
  Button,
  Group,
  Icon,
  Select,
  Stack,
  Text,
} from "metabase/ui";
import type * as Lib from "metabase-lib";
import type { DashCardId, TableId } from "metabase-types/api";

import S from "./CardQuerySidebar.module.css";
import { DataSourcePicker } from "./DataSourcePicker";
import { addCardSeries, applyCardDraft } from "./actions";
import { generateAdhocCardId } from "./adhoc-card";
import {
  type BreakoutDraft,
  type BuiltSeries,
  type CardDraft,
  type LinkedSeries,
  addBreakout,
  addSeries,
  createDraftId,
  getBreakoutLabel,
  getColumnName,
  getGroupingColumns,
  getSeriesLabel,
  getUnmatchedBreakouts,
  getValueChoiceKey,
  getValueChoices,
  isBuiltSeries,
  removeBreakout,
  removeSeries,
  setBreakoutColumn,
  setSeriesValue,
  withOperator,
} from "./card-draft";

type CardSeriesEditorProps = {
  dashcardId: DashCardId;
  draft: CardDraft;
};

/**
 * PROTOTYPE: the Data tab. A card is a list of series, each its own query, and a list of
 * groupings they share. Every grouping shows which column each series uses for it, because the
 * series can come from different tables.
 */
export function CardSeriesEditor({ dashcardId, draft }: CardSeriesEditorProps) {
  const dispatch = useDispatch();
  const [isAdding, setIsAdding] = useState(draft.series.length === 0);
  const builtSeries = draft.series.filter(isBuiltSeries);

  const handleChange = (nextDraft: CardDraft) =>
    dispatch(applyCardDraft({ dashcardId, draft: nextDraft }));

  const handlePickSource = (sourceId: TableId) => {
    setIsAdding(false);
    dispatch(addCardSeries({ dashcardId, draft, sourceId }));
  };

  // a new aggregation on a table the card already uses skips picking the table
  const handleAddOnSameTable = (series: BuiltSeries) => {
    setIsAdding(false);
    handleChange(
      addSeries(draft, {
        ...series,
        id: createDraftId("series"),
        cardId: generateAdhocCardId(),
        value: null,
      }),
    );
  };

  return (
    <Stack gap={0}>
      <Box className={S.Section}>
        <Text className={S.Label}>{t`Series`}</Text>
        {draft.series.map((series) =>
          series.kind === "built" ? (
            <BuiltSeriesItem
              key={series.id}
              series={series}
              draft={draft}
              onChange={handleChange}
            />
          ) : (
            <LinkedSeriesItem
              key={series.id}
              series={series}
              onRemove={() => handleChange(removeSeries(draft, series.id))}
            />
          ),
        )}
        {!isAdding && (
          <Box>
            <Button
              variant="subtle"
              leftSection={<Icon name="add" />}
              onClick={() => setIsAdding(true)}
            >{t`Add series`}</Button>
          </Box>
        )}
      </Box>
      {isAdding && (
        <>
          <DataSourcePicker
            label={t`Add a series`}
            onChange={handlePickSource}
          />
          <SameTableShortcuts
            builtSeries={builtSeries}
            onPick={handleAddOnSameTable}
          />
        </>
      )}
      {draft.series.length > 0 && (
        <Box className={S.Section}>
          <Text className={S.Label}>{t`Group by`}</Text>
          {draft.breakouts.map((breakout) => (
            <BreakoutItem
              key={breakout.id}
              breakout={breakout}
              draft={draft}
              onChange={handleChange}
            />
          ))}
          <AddBreakout draft={draft} onChange={handleChange} />
        </Box>
      )}
    </Stack>
  );
}

type ItemProps = {
  draft: CardDraft;
  onChange: (draft: CardDraft) => void;
};

function ItemHeader({
  title,
  subtitle,
  removeLabel,
  onRemove,
}: {
  title: string;
  subtitle?: string;
  removeLabel: string;
  onRemove: () => void;
}) {
  return (
    <Group justify="space-between" wrap="nowrap" align="flex-start">
      <Box miw={0}>
        <Text fw="bold" truncate>
          {title}
        </Text>
        {subtitle != null && (
          <Text c="text-secondary" size="sm">
            {subtitle}
          </Text>
        )}
      </Box>
      <ActionIcon variant="subtle" aria-label={removeLabel} onClick={onRemove}>
        <Icon name="close" />
      </ActionIcon>
    </Group>
  );
}

/** A series built here: what it measures can be changed, and it follows the card's groupings. */
function BuiltSeriesItem({
  series,
  draft,
  onChange,
}: ItemProps & { series: BuiltSeries }) {
  const { base, value } = series;
  const choices = getValueChoices(base);
  const operators =
    value?.type === "column"
      ? getColumnOperatorOptions(base, value.column)
      : [];
  const unmatched = getUnmatchedBreakouts(series, draft.breakouts);

  return (
    <Stack gap="xs" data-testid="card-series">
      <ItemHeader
        title={getSeriesLabel(series)}
        subtitle={series.sourceName}
        removeLabel={t`Remove series`}
        onRemove={() => onChange(removeSeries(draft, series.id))}
      />
      <Select
        searchable
        aria-label={t`What to measure`}
        placeholder={t`Pick what to measure…`}
        value={value == null ? null : getValueChoiceKey(base, value)}
        data={choices.map(({ key, label }) => ({ value: key, label }))}
        onChange={(key) => {
          const choice = choices.find((choice) => choice.key === key);
          if (choice != null) {
            onChange(setSeriesValue(draft, series.id, choice.value));
          }
        }}
      />
      {value?.type === "column" && operators.length > 0 && (
        <Select
          aria-label={t`How to measure it`}
          value={value.operatorShortName}
          data={operators.map(({ shortName, displayName }) => ({
            value: shortName,
            label: displayName,
          }))}
          onChange={(shortName) => {
            if (shortName != null) {
              onChange(
                setSeriesValue(
                  draft,
                  series.id,
                  withOperator(value, shortName),
                ),
              );
            }
          }}
        />
      )}
      {value != null && unmatched.length > 0 && (
        <Text c="feedback-warning" size="sm">
          {t`Not on the chart: no matching column for ${unmatched
            .map((breakout) => getBreakoutLabel(draft, breakout))
            .join(", ")}.`}
        </Text>
      )}
    </Stack>
  );
}

/** A saved question shown as it is. */
function LinkedSeriesItem({
  series,
  onRemove,
}: {
  series: LinkedSeries;
  onRemove: () => void;
}) {
  return (
    <Stack gap="xs" data-testid="card-series">
      <ItemHeader
        title={getSeriesLabel(series)}
        subtitle={t`Linked question · it keeps its own data and grouping`}
        removeLabel={t`Remove series`}
        onRemove={onRemove}
      />
    </Stack>
  );
}

/** One "New aggregation on …" button per table the card already uses. */
function SameTableShortcuts({
  builtSeries,
  onPick,
}: {
  builtSeries: BuiltSeries[];
  onPick: (series: BuiltSeries) => void;
}) {
  const firstPerTable = builtSeries.filter(
    (series, index) =>
      builtSeries.findIndex(
        (other) => other.sourceName === series.sourceName,
      ) === index,
  );
  if (firstPerTable.length === 0) {
    return null;
  }
  return (
    <Stack gap={0} px="lg" pb="md" align="flex-start">
      {firstPerTable.map((series) => (
        <Button key={series.id} variant="subtle" onClick={() => onPick(series)}>
          {t`New aggregation on ${series.sourceName}`}
        </Button>
      ))}
    </Stack>
  );
}

function getColumnOptions(series: BuiltSeries) {
  const columns = getGroupingColumns(series.base);
  return {
    columns,
    data: columns.map((column, index) => ({
      value: String(index),
      label: getColumnName(series.base, column),
    })),
  };
}

/** Which of a series' columns a grouping uses for it. */
function ColumnMatch({
  series,
  column,
  onChange,
}: {
  series: BuiltSeries;
  column: Lib.ColumnMetadata | null;
  onChange: (column: Lib.ColumnMetadata | null) => void;
}) {
  const { columns, data } = getColumnOptions(series);
  const columnKey = column == null ? null : getItemKey(series.base, column);
  const index = columns.findIndex(
    (candidate) => getItemKey(series.base, candidate) === columnKey,
  );
  return (
    <Select
      searchable
      clearable
      label={`${getSeriesLabel(series)} · ${series.sourceName}`}
      placeholder={t`No matching column`}
      error={column == null}
      value={index < 0 ? null : String(index)}
      data={data}
      onChange={(value) =>
        onChange(value == null ? null : (columns[Number(value)] ?? null))
      }
    />
  );
}

/** A grouping, with the column every series uses for it. */
function BreakoutItem({
  breakout,
  draft,
  onChange,
}: ItemProps & { breakout: BreakoutDraft }) {
  return (
    <Stack gap="xs" data-testid="card-breakout">
      <ItemHeader
        title={getBreakoutLabel(draft, breakout)}
        removeLabel={t`Remove grouping`}
        onRemove={() => onChange(removeBreakout(draft, breakout.id))}
      />
      {draft.series.map((series) =>
        series.kind === "built" ? (
          <ColumnMatch
            key={series.id}
            series={series}
            column={breakout.columns[series.id] ?? null}
            onChange={(column) =>
              onChange(setBreakoutColumn(draft, breakout.id, series.id, column))
            }
          />
        ) : (
          <Text key={series.id} c="text-secondary" size="sm">
            {t`${getSeriesLabel(series)} keeps its own grouping`}
          </Text>
        ),
      )}
    </Stack>
  );
}

/** Adds a grouping from the columns of the card's first built series; the rest are matched to it. */
function AddBreakout({ draft, onChange }: ItemProps) {
  const reference = draft.series.find(isBuiltSeries);
  if (reference == null) {
    return (
      <Text c="text-secondary" size="sm">
        {t`A linked question brings its own grouping.`}
      </Text>
    );
  }
  const { columns, data } = getColumnOptions(reference);
  return (
    <Select
      searchable
      aria-label={t`Add a grouping`}
      placeholder={t`Add a grouping…`}
      value={null}
      data={data}
      onChange={(value) => {
        const column = value == null ? undefined : columns[Number(value)];
        if (column != null) {
          onChange(addBreakout(draft, reference, column));
        }
      }}
    />
  );
}
