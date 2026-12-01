import { useMemo, useState } from "react";
import { t } from "ttag";

import {
  skipToken,
  useGetCardDimensionOptionsQuery,
  useSearchQuery,
} from "metabase/api";
import { ColorSelector } from "metabase/common/components/ColorSelector";
import { EditableText } from "metabase/common/components/EditableText";
import { useDebouncedValue } from "metabase/common/hooks/use-debounced-value";
// The dimension picker of the metrics explorer is reused here as it is.
// Moving it to a shared module is not worth it before the design settles.
// eslint-disable-next-line boundaries/element-types
import { CategoryButton } from "metabase/metrics-viewer/components/DimensionPickerSidebar/components/CategoryButton";
// eslint-disable-next-line boundaries/element-types
import { MetricDimensionSelect } from "metabase/metrics-viewer/components/DimensionPickerSidebar/components/MetricDimensionSelect";
import { useDispatch, useSelector } from "metabase/redux";
import {
  ActionIcon,
  Badge,
  Box,
  Button,
  Center,
  Flex,
  Icon,
  Loader,
  Select,
  Stack,
  Text,
  TextInput,
  Tooltip,
  UnstyledButton,
} from "metabase/ui";
import { getNamedAccentColors } from "metabase/ui/colors/groups";
import {
  getCurrentVisualizerState,
  getDatasets,
  getIsLoading,
  getUsedDataSources,
  getVisualizerColumnValuesMapping,
  getVisualizerComputedSettings,
  getVisualizerRawSeries,
  getVisualizerRawSettings,
} from "metabase/visualizer/selectors";
import { isDataSourceNameRef } from "metabase/visualizer/utils";
import {
  addDataSource,
  removeDataSource,
  setSeriesDimension,
  setVisualizationAxis,
} from "metabase/visualizer/visualizer.slice";
import { SERIES_SETTING_KEY, getSeriesVizSettingsKey } from "metabase/viz-core";
import type {
  CardDimensionOptions,
  DashboardId,
  IconName,
  VisualizerColumnReference,
  VisualizerColumnValueSource,
  VisualizerDataSource,
  VisualizerDataSourceId,
  VisualizerDimensionAxis,
  VisualizerDimensionKind,
  VisualizerDimensionOption,
} from "metabase-types/api";

import S from "./VisualizationEditor.module.css";
import { SeriesSettings, useUpdateSeriesSettings } from "./settings";

const getTemporalUnits = () => [
  { value: "day", label: t`Day` },
  { value: "week", label: t`Week` },
  { value: "month", label: t`Month` },
  { value: "quarter", label: t`Quarter` },
  { value: "year", label: t`Year` },
];

const DEFAULT_TEMPORAL_UNIT = "month";

const isColumnRef = (
  source: VisualizerColumnValueSource,
): source is VisualizerColumnReference => !isDataSourceNameRef(source);

const getOptionKey = (option: {
  fieldId: number;
  sourceFieldId?: number | null;
}) => `${option.fieldId}:${option.sourceFieldId ?? ""}`;

// Use the stored settings: with several questions the chart splits into one
// series per question, and the computed settings describe only the first one.
function useDataSettings() {
  const rawSettings = useSelector(getVisualizerRawSettings);
  const computedSettings = useSelector(getVisualizerComputedSettings);
  return {
    dimensions:
      rawSettings["graph.dimensions"] ?? computedSettings["graph.dimensions"],
    metrics: rawSettings["graph.metrics"] ?? computedSettings["graph.metrics"],
  };
}

function useAxisColumn() {
  const { dimensions } = useDataSettings();
  const columnValuesMapping = useSelector(getVisualizerColumnValuesMapping);
  const datasets = useSelector(getDatasets);

  const dimensionName = dimensions?.[0];
  const ref = dimensionName
    ? columnValuesMapping[dimensionName]?.find(isColumnRef)
    : undefined;
  const column = ref
    ? datasets[ref.sourceId]?.data?.cols.find(
        (col) => col.name === ref.originalName,
      )
    : undefined;

  return { sourceId: ref?.sourceId, column };
}

const KIND_ORDER: VisualizerDimensionKind[] = [
  "time",
  "geo",
  "category",
  "boolean",
  "numeric",
];

export const KIND_ICONS: Record<VisualizerDimensionKind, IconName> = {
  time: "calendar",
  geo: "location",
  category: "string",
  boolean: "io",
  numeric: "int",
};

const COLLAPSED_CATEGORY_COUNT = 8;

export type AxisCategory = {
  key: string;
  name: string;
  kind: VisualizerDimensionKind;
  optionsBySource: Partial<
    Record<VisualizerDataSourceId, VisualizerDimensionOption[]>
  >;
};

type SourceColumn = {
  fieldId: number;
  sourceFieldId: number | null;
  unit: string | null;
};

const isSameColumn = (
  a: { fieldId?: number | null; sourceFieldId?: number | null },
  b: { fieldId?: number | null; sourceFieldId?: number | null },
) =>
  a.fieldId === b.fieldId &&
  (a.sourceFieldId ?? null) === (b.sourceFieldId ?? null);

// The column that a question uses for the x-axis: the group-by of its dataset.
function useSourceColumns() {
  const datasets = useSelector(getDatasets);
  return useMemo(() => {
    const result: Partial<Record<VisualizerDataSourceId, SourceColumn>> = {};
    Object.entries(datasets).forEach(([sourceId, dataset]) => {
      const column = dataset?.data?.cols.find(
        (col) => col.source === "breakout",
      );
      if (column && typeof column.id === "number") {
        // The datasets are keyed by data source id, but Object.entries gives
        // plain strings.
        result[sourceId as VisualizerDataSourceId] = {
          fieldId: column.id,
          sourceFieldId: column.fk_field_id ?? null,
          unit: column.unit ?? null,
        };
      }
    });
    return result;
  }, [datasets]);
}

// The dimension categories that every question has a column of, as in the
// metrics explorer: time, geo types, and columns with the same name.
function getAxisCategories(
  sources: VisualizerDataSource[],
  optionsByCard: Record<string, CardDimensionOptions>,
) {
  const categories = new Map<string, AxisCategory>();
  sources.forEach((source) => {
    const options = optionsByCard[source.sourceId];
    const columns = options?.supported ? (options.columns ?? []) : [];
    columns.forEach((column) => {
      const category = categories.get(column.categoryKey) ?? {
        key: column.categoryKey,
        name: column.categoryName,
        kind: column.kind,
        optionsBySource: {},
      };
      (category.optionsBySource[source.id] ??= []).push(column);
      categories.set(column.categoryKey, category);
    });
  });
  return [...categories.values()]
    .filter((category) =>
      sources.every((source) => category.optionsBySource[source.id]?.length),
    )
    .sort((a, b) => KIND_ORDER.indexOf(a.kind) - KIND_ORDER.indexOf(b.kind));
}

export type SeriesItem = {
  key: string;
  name: string;
  defaultName: string;
  color: string | undefined;
};

// The series of the chart for each question, with the keys that the chart uses
// for the series settings. A renamed series keeps its key, because the key
// comes from the question name, not from the series title.
export function useSeriesBySource() {
  const rawSeries = useSelector(getVisualizerRawSeries);
  const rawSettings = useSelector(getVisualizerRawSettings);
  const computedSettings = useSelector(getVisualizerComputedSettings);
  const columnValuesMapping = useSelector(getVisualizerColumnValuesMapping);

  return useMemo(() => {
    const result: Partial<Record<VisualizerDataSourceId, SeriesItem[]>> = {};
    const hasMultipleCards = rawSeries.length > 1;
    const colors =
      // The computed settings have no type for this key. viz-core computes
      // it as a map from the series key to its color.
      (computedSettings["series_settings.colors"] as SeriesColors) ?? {};
    rawSeries.forEach(({ card, data }, index) => {
      const metrics = (card.visualization_settings["graph.metrics"] ?? [])
        .filter((name): name is string => name != null)
        .flatMap((name) => {
          const column = data?.cols.find((col) => col.name === name);
          return column ? [column] : [];
        });
      metrics.forEach((column) => {
        const ref = columnValuesMapping[column.name]?.find(isColumnRef);
        if (!ref) {
          return;
        }
        const key = getSeriesVizSettingsKey(
          column,
          hasMultipleCards,
          index === 0,
          metrics.length,
          null,
          card.name,
        );
        const defaultName =
          !hasMultipleCards || !card.name
            ? column.display_name
            : metrics.length === 1
              ? card.name
              : `${card.name}: ${column.display_name}`;
        (result[ref.sourceId] ??= []).push({
          key,
          defaultName,
          name: rawSettings[SERIES_SETTING_KEY]?.[key]?.title ?? defaultName,
          color: colors[key],
        });
      });
    });
    return result;
  }, [rawSeries, rawSettings, computedSettings, columnValuesMapping]);
}

/**
 * Everything the "Data" tab shows: the questions of the chart with their
 * series, the shared x-axis, and the dimensions it can change to.
 */
export function useSeriesData() {
  const isLoading = useSelector(getIsLoading);
  const dataSources = useSelector(getUsedDataSources);
  const { dimensionOverrides = {} } = useSelector(getCurrentVisualizerState);
  const { sourceId: mainSourceId, column: axisColumn } = useAxisColumn();
  const seriesBySource = useSeriesBySource();

  const cardIds = dataSources.map((source) => source.sourceId);
  const { data: optionsByCard = {} } = useGetCardDimensionOptionsQuery(
    cardIds.length > 0
      ? { card_ids: cardIds, include_columns: true }
      : skipToken,
  );

  const sourceColumns = useSourceColumns();

  const orderedSources = useMemo(
    () =>
      [...dataSources].sort(
        (a, b) => Number(b.id === mainSourceId) - Number(a.id === mainSourceId),
      ),
    [dataSources, mainSourceId],
  );

  const categories = useMemo(
    () => getAxisCategories(orderedSources, optionsByCard),
    [orderedSources, optionsByCard],
  );

  const mainSource = orderedSources[0];
  const mainOptions = mainSource
    ? optionsByCard[mainSource.sourceId]
    : undefined;
  const mainColumn = mainSource ? sourceColumns[mainSource.id] : undefined;
  const mainOption =
    mainOptions?.supported && mainColumn
      ? mainOptions.columns?.find((option) => isSameColumn(option, mainColumn))
      : undefined;
  const axis: VisualizerDimensionAxis | undefined =
    mainOption && mainColumn
      ? {
          key: mainOption.categoryKey,
          temporalUnit: mainOption.temporal
            ? (mainColumn.unit ?? DEFAULT_TEMPORAL_UNIT)
            : null,
          fieldId: mainColumn.fieldId,
          sourceFieldId: mainColumn.sourceFieldId,
          displayName: mainOption.categoryName,
        }
      : undefined;
  const unsupportedSources = orderedSources.filter(
    (source) => optionsByCard[source.sourceId]?.supported === false,
  );

  return {
    isLoading,
    dataSources,
    dimensionOverrides,
    mainSourceId,
    axisColumn,
    seriesBySource,
    optionsByCard,
    sourceColumns,
    orderedSources,
    categories,
    axis,
    unsupportedSources,
  };
}

export function SeriesManager({
  dashboardId,
}: {
  dashboardId: DashboardId | undefined;
}) {
  const {
    isLoading,
    dataSources,
    dimensionOverrides,
    mainSourceId,
    axisColumn,
    seriesBySource,
    optionsByCard,
    sourceColumns,
    orderedSources,
    categories,
    axis,
    unsupportedSources,
  } = useSeriesData();
  const [isPickerOpen, setPickerOpen] = useState(false);

  return (
    <Stack gap="lg" p="lg">
      <Stack gap="xs">
        {orderedSources.map((source) => {
          const options = optionsByCard[source.sourceId];
          return (
            <SourceRow
              key={source.id}
              source={source}
              series={seriesBySource[source.id] ?? []}
              isMain={source.id === mainSourceId}
              canRemove={source.id !== mainSourceId}
              regroupNote={
                dimensionOverrides[source.id] && options?.supported
                  ? options.current
                    ? t`Regrouped for this chart. The question is grouped by ${options.current.displayName}.`
                    : t`Grouped for this chart. It has no grouping of its own.`
                  : undefined
              }
            />
          );
        })}
      </Stack>

      {axis &&
        (isPickerOpen ? (
          <QuestionPicker
            axis={axis}
            usedSourceIds={dataSources.map((source) => source.id)}
            dashboardId={dashboardId}
            onClose={() => setPickerOpen(false)}
          />
        ) : (
          <Button
            leftSection={<Icon name="add" />}
            onClick={() => setPickerOpen(true)}
          >{t`Add series`}</Button>
        ))}

      <AxisCategories
        axis={axis}
        axisColumnName={axisColumn?.display_name}
        categories={categories}
        sources={orderedSources}
        unsupportedSources={unsupportedSources}
        optionsByCard={optionsByCard}
        sourceColumns={sourceColumns}
        isLoading={isLoading}
      />
    </Stack>
  );
}

/** The changes of the shared x-axis: another dimension, time unit or column. */
export function useAxisActions({
  axis,
  sources,
  optionsByCard,
  sourceColumns,
}: {
  axis: VisualizerDimensionAxis | undefined;
  sources: VisualizerDataSource[];
  optionsByCard: Record<string, CardDimensionOptions>;
  sourceColumns: Partial<Record<VisualizerDataSourceId, SourceColumn>>;
}) {
  const dispatch = useDispatch();

  const selectCategory = (category: AxisCategory) => {
    const [mainSource] = sources;
    const mainColumn = sourceColumns[mainSource.id];
    const mainOptions = category.optionsBySource[mainSource.id] ?? [];
    const mainOption =
      (mainColumn &&
        mainOptions.find((option) => isSameColumn(option, mainColumn))) ||
      mainOptions.find((option) => option.sourceFieldId === null) ||
      mainOptions[0];
    dispatch(
      setVisualizationAxis({
        key: category.key,
        temporalUnit:
          category.kind === "time"
            ? (axis?.temporalUnit ?? DEFAULT_TEMPORAL_UNIT)
            : null,
        fieldId: mainOption?.fieldId,
        sourceFieldId: mainOption?.sourceFieldId,
        displayName: category.name,
      }),
    );
  };

  const changeUnit = (unit: string | null) => {
    if (axis && unit) {
      dispatch(setVisualizationAxis({ ...axis, temporalUnit: unit }));
    }
  };

  const changeColumn = (
    source: VisualizerDataSource,
    option: VisualizerDimensionOption,
  ) => {
    const options = optionsByCard[source.sourceId];
    const current = options?.supported ? options.current : null;
    const temporalUnit = option.temporal ? (axis?.temporalUnit ?? null) : null;
    // Picking the own group-by of the question removes the override.
    const isOwnGroupBy =
      current != null &&
      isSameColumn(current, option) &&
      (current.temporalUnit ?? null) === temporalUnit;
    dispatch(
      setSeriesDimension({
        sourceId: source.id,
        override: isOwnGroupBy
          ? undefined
          : {
              fieldId: option.fieldId,
              sourceFieldId: option.sourceFieldId,
              temporalUnit,
            },
      }),
    );
  };

  return { selectCategory, changeUnit, changeColumn };
}

function AxisCategories({
  axis,
  axisColumnName,
  categories,
  sources,
  unsupportedSources,
  optionsByCard,
  sourceColumns,
  isLoading,
}: {
  axis: VisualizerDimensionAxis | undefined;
  axisColumnName: string | undefined;
  categories: AxisCategory[];
  sources: VisualizerDataSource[];
  unsupportedSources: VisualizerDataSource[];
  optionsByCard: Record<string, CardDimensionOptions>;
  sourceColumns: Partial<Record<VisualizerDataSourceId, SourceColumn>>;
  isLoading: boolean;
}) {
  const [isExpanded, setExpanded] = useState(true);
  const [showAll, setShowAll] = useState(false);
  const [search, setSearch] = useState("");

  const visibleCategories = useMemo(() => {
    const query = search.trim().toLowerCase();
    if (query) {
      return categories.filter((category) =>
        category.name.toLowerCase().includes(query),
      );
    }
    if (showAll || categories.length <= COLLAPSED_CATEGORY_COUNT) {
      return categories;
    }
    const visible = categories.slice(0, COLLAPSED_CATEGORY_COUNT);
    const selected = categories.find((category) => category.key === axis?.key);
    return selected && !visible.includes(selected)
      ? [...visible, selected]
      : visible;
  }, [categories, search, showAll, axis?.key]);

  const { selectCategory, changeUnit, changeColumn } = useAxisActions({
    axis,
    sources,
    optionsByCard,
    sourceColumns,
  });

  const handleSelectCategory = (category: AxisCategory) => {
    if (category.key === axis?.key) {
      setExpanded((value) => !value);
      return;
    }
    selectCategory(category);
    setExpanded(true);
  };

  if (unsupportedSources.length > 0 || !axis) {
    return (
      <Stack gap="xs">
        <Text fw="bold" c="text-secondary" size="sm">{t`Shared x-axis`}</Text>
        <Text fw="bold">{axisColumnName ?? t`None`}</Text>
        <Text size="sm" c="text-secondary">
          {unsupportedSources.length > 0
            ? t`The x-axis can't change, because ${unsupportedSources
                .map((source) => source.name)
                .join(", ")} can't be regrouped.`
            : t`This chart has no x-axis that can change.`}
        </Text>
      </Stack>
    );
  }

  return (
    <Stack gap="xs">
      <Text fw="bold" c="text-secondary" size="sm">{t`Shared x-axis`}</Text>
      {categories.length > COLLAPSED_CATEGORY_COUNT && (
        <TextInput
          size="sm"
          placeholder={t`Search dimensions`}
          leftSection={<Icon name="search" />}
          value={search}
          onChange={(event) => setSearch(event.currentTarget.value)}
        />
      )}
      <Stack gap={2}>
        {visibleCategories.map((category) => {
          const isSelected = category.key === axis.key;
          return (
            <Box key={category.key}>
              <CategoryButton
                item={{ name: category.name, icon: KIND_ICONS[category.kind] }}
                isSelected={isSelected}
                canConfigure={isSelected}
                isExpanded={isSelected && isExpanded}
                onClick={() => handleSelectCategory(category)}
                onConfigure={() => setExpanded((value) => !value)}
              />
              {isSelected && isExpanded && (
                <Box pl="2rem" pt="xs" pb="sm">
                  <AxisCategoryOptions
                    category={category}
                    axis={axis}
                    sources={sources}
                    sourceColumns={sourceColumns}
                    isLoading={isLoading}
                    onChangeUnit={changeUnit}
                    onChangeColumn={changeColumn}
                  />
                </Box>
              )}
            </Box>
          );
        })}
      </Stack>
      {!search && categories.length > COLLAPSED_CATEGORY_COUNT && (
        <Button variant="subtle" onClick={() => setShowAll((value) => !value)}>
          {showAll ? t`Show fewer` : t`See all ${categories.length} dimensions`}
        </Button>
      )}
    </Stack>
  );
}

/**
 * The options of the dimension the x-axis uses: the time grouping, and the
 * column of each question when it has several of that kind.
 */
export function AxisCategoryOptions({
  category,
  axis,
  sources,
  sourceColumns,
  isLoading,
  onChangeUnit,
  onChangeColumn,
}: {
  category: AxisCategory;
  axis: VisualizerDimensionAxis;
  sources: VisualizerDataSource[];
  sourceColumns: Partial<Record<VisualizerDataSourceId, SourceColumn>>;
  isLoading: boolean;
  onChangeUnit: (unit: string | null) => void;
  onChangeColumn: (
    source: VisualizerDataSource,
    option: VisualizerDimensionOption,
  ) => void;
}) {
  return (
    <Stack gap="xs">
      {category.kind === "time" && (
        <Select
          size="sm"
          label={t`Time grouping`}
          data={getTemporalUnits()}
          value={axis.temporalUnit ?? DEFAULT_TEMPORAL_UNIT}
          onChange={onChangeUnit}
          disabled={isLoading}
        />
      )}
      {sources.map((source) => {
        const options = category.optionsBySource[source.id] ?? [];
        const column = sourceColumns[source.id];
        const value = column ? getOptionKey(column) : null;
        return (
          <MetricDimensionSelect
            key={source.id}
            row={{
              metricName: source.name,
              isExpressionToken: false,
              value,
              options: options.map((option) => ({
                value: getOptionKey(option),
                label: option.displayName,
                icon: KIND_ICONS[option.kind],
              })),
            }}
            onChange={(key) => {
              const option = options.find(
                (option) => getOptionKey(option) === key,
              );
              if (option && key !== value) {
                onChangeColumn(source, option);
              }
            }}
          />
        );
      })}
    </Stack>
  );
}

function SourceRow({
  source,
  series,
  isMain,
  canRemove,
  regroupNote,
}: {
  source: VisualizerDataSource;
  series: SeriesItem[];
  isMain: boolean;
  canRemove: boolean;
  regroupNote: string | undefined;
}) {
  const dispatch = useDispatch();
  const [isExpanded, setExpanded] = useState(false);
  const updateSeriesSettings = useUpdateSeriesSettings();
  const showSourceName = series.length !== 1 || series[0].name !== source.name;

  return (
    <Stack className={S.SourceRow} gap={0}>
      <Flex align="flex-start" gap="sm" p="sm">
        <Stack gap={4} flex={1} miw={0}>
          {series.map((item) => (
            <Flex key={item.key} align="center" gap="sm" miw={0}>
              {item.color && (
                <ColorSelector
                  value={item.color}
                  colors={getNamedAccentColors()}
                  pillSize="small"
                  onChange={(color) =>
                    updateSeriesSettings(item.key, { color })
                  }
                />
              )}
              <EditableText
                className={S.SeriesName}
                initialValue={item.name}
                placeholder={item.defaultName}
                isOptional
                onChange={(title) =>
                  updateSeriesSettings(item.key, {
                    title: title.trim() || undefined,
                  })
                }
              />
            </Flex>
          ))}
          {(showSourceName || isMain) && (
            <Flex align="center" gap="xs" pl={series.length > 0 ? 28 : 0}>
              {showSourceName && (
                <Text size="sm" c="text-secondary" truncate>
                  {source.name}
                </Text>
              )}
              {isMain && <Badge size="xs">{t`Main`}</Badge>}
            </Flex>
          )}
          {regroupNote && (
            <Flex align="center" gap={4} pl={series.length > 0 ? 28 : 0}>
              <Icon name="arrow_split" size={12} c="text-secondary" />
              <Text size="xs" c="text-secondary">
                {regroupNote}
              </Text>
            </Flex>
          )}
        </Stack>
        <Flex gap={2}>
          {series.length > 0 && (
            <Tooltip label={isExpanded ? t`Hide settings` : t`Series settings`}>
              <ActionIcon
                variant={isExpanded ? "filled" : "subtle"}
                aria-label={t`Settings of ${source.name}`}
                aria-expanded={isExpanded}
                onClick={() => setExpanded((value) => !value)}
              >
                <Icon name="palette" />
              </ActionIcon>
            </Tooltip>
          )}
          {canRemove && (
            <Tooltip label={t`Remove from this chart`}>
              <ActionIcon
                variant="subtle"
                aria-label={t`Remove ${source.name}`}
                onClick={() => dispatch(removeDataSource({ source }))}
              >
                <Icon name="close" />
              </ActionIcon>
            </Tooltip>
          )}
        </Flex>
      </Flex>
      {isExpanded &&
        series.map((item) => (
          <Box key={item.key} className={S.SeriesSettings} p="sm">
            {series.length > 1 && (
              <Text size="sm" fw="bold" pt="sm">
                {item.name}
              </Text>
            )}
            <SeriesSettings seriesKey={item.key} />
          </Box>
        ))}
    </Stack>
  );
}

// The colors of the series, by series key
type SeriesColors = Record<string, string> | undefined;

type PickerItem = {
  id: number;
  name: string;
  /** The dashboard of a dashboard question, otherwise its collection */
  location: { name: string; icon: IconName } | undefined;
  options: CardDimensionOptions | undefined;
};

// The name of the x-axis, with its time unit when it has one, e.g. "Time: Month"
function getAxisName(axis: VisualizerDimensionAxis) {
  const unit = getTemporalUnits().find(
    ({ value }) => value === axis.temporalUnit,
  );
  const name = axis.displayName ?? "";
  return unit ? `${name}: ${unit.label}` : name;
}

function getIncompatibleReason(item: PickerItem) {
  const options = item.options;
  if (!options) {
    return t`Can't be regrouped`;
  }
  if (!options.supported) {
    return options.reason;
  }
  return options.axis?.status === "incompatible"
    ? options.axis.reason
    : undefined;
}

export function QuestionPicker({
  axis,
  usedSourceIds,
  dashboardId,
  isEmbedded = false,
  onClose,
}: {
  axis: VisualizerDimensionAxis;
  usedSourceIds: VisualizerDataSourceId[];
  dashboardId: DashboardId | undefined;
  /** PROTOTYPE: no box around the picker and no close button of its own. */
  isEmbedded?: boolean;
  onClose: () => void;
}) {
  const dispatch = useDispatch();
  const [search, setSearch] = useState("");
  const [showIncompatible, setShowIncompatible] = useState(false);
  const debouncedSearch = useDebouncedValue(search, 300);

  const { data: searchData, isFetching: isSearching } = useSearchQuery({
    q: debouncedSearch || undefined,
    limit: 200,
    models: ["card", "dataset", "metric"],
    include_dashboard_questions: true,
    context: "data-picker",
  });

  const candidates = useMemo(
    () =>
      (searchData?.data ?? [])
        .filter(
          (item) =>
            !usedSourceIds.includes(`card:${Number(item.id)}`) &&
            (!item.dashboard || item.dashboard.id === dashboardId),
        )
        .map((item) => ({
          id: Number(item.id),
          name: item.name,
          location: item.dashboard
            ? { name: item.dashboard.name, icon: "dashboard" as const }
            : item.collection?.name
              ? { name: item.collection.name, icon: "folder" as const }
              : undefined,
        }))
        .sort((a, b) => a.name.localeCompare(b.name)),
    [searchData, usedSourceIds, dashboardId],
  );

  const { data: optionsByCard, isFetching: isMatching } =
    useGetCardDimensionOptionsQuery(
      candidates.length > 0
        ? { card_ids: candidates.map((item) => item.id), axis }
        : skipToken,
    );

  const { matching, regrouped, incompatible } = useMemo(() => {
    const items: PickerItem[] = candidates.map((item) => ({
      ...item,
      options: optionsByCard?.[item.id],
    }));
    const status = (item: PickerItem) =>
      item.options?.supported ? item.options.axis?.status : undefined;
    return {
      matching: items.filter((item) => status(item) === "match"),
      regrouped: items.filter((item) => status(item) === "regroup"),
      incompatible: items.filter(
        (item) => status(item) !== "match" && status(item) !== "regroup",
      ),
    };
  }, [candidates, optionsByCard]);

  const handleAdd = (item: PickerItem) => {
    const match = item.options?.supported ? item.options.axis : undefined;
    dispatch(
      addDataSource({
        id: `card:${item.id}`,
        dimensionOverride:
          match?.status === "regroup" ? match.override : undefined,
      }),
    );
    onClose();
  };

  const isPending =
    (isSearching && !searchData) || (isMatching && !optionsByCard);

  return (
    <Stack
      gap="xs"
      className={isEmbedded ? S.PickerEmbedded : S.Picker}
      p={isEmbedded ? 0 : "sm"}
    >
      <Flex align="center" gap="xs">
        <TextInput
          flex={1}
          autoFocus
          placeholder={t`Search questions and metrics`}
          leftSection={isEmbedded ? undefined : <Icon name="search" />}
          value={search}
          onChange={(event) => setSearch(event.currentTarget.value)}
        />
        {!isEmbedded && (
          <ActionIcon variant="subtle" aria-label={t`Close`} onClick={onClose}>
            <Icon name="close" />
          </ActionIcon>
        )}
      </Flex>

      {isPending ? (
        <Center className={isEmbedded ? S.PickerLoader : undefined}>
          <Loader size={isEmbedded ? "xl" : "sm"} />
        </Center>
      ) : (
        <>
          <PickerGroup
            title={t`Same x-axis`}
            items={matching}
            onAdd={handleAdd}
          />
          <PickerGroup
            title={t`Can be regrouped by ${getAxisName(axis)}`}
            items={regrouped}
            onAdd={handleAdd}
          />
          {matching.length === 0 && regrouped.length === 0 && (
            <Text c="text-secondary" p="sm">
              {t`No questions can use this x-axis.`}
            </Text>
          )}
        </>
      )}

      {!isPending && incompatible.length > 0 && (
        <Stack gap={0}>
          <UnstyledButton
            className={S.PickerItem}
            onClick={() => setShowIncompatible((value) => !value)}
          >
            <Text size="sm" c="text-secondary">
              {showIncompatible
                ? t`Hide questions that can't use this x-axis`
                : t`${incompatible.length} questions can't use this x-axis`}
            </Text>
          </UnstyledButton>
          {showIncompatible &&
            incompatible.map((item) => (
              <Box key={item.id} className={S.PickerItemDisabled}>
                <Text c="text-secondary" truncate>
                  {item.name}
                </Text>
                <Text size="xs" c="text-secondary">
                  {getIncompatibleReason(item)}
                </Text>
              </Box>
            ))}
        </Stack>
      )}
    </Stack>
  );
}

function PickerGroup({
  title,
  items,
  onAdd,
}: {
  title: string;
  items: PickerItem[];
  onAdd: (item: PickerItem) => void;
}) {
  if (items.length === 0) {
    return null;
  }
  return (
    <Stack gap={0}>
      <Text size="xs" fw="bold" c="text-secondary" px="sm" pt="xs">
        {title}
      </Text>
      {items.map((item) => (
        <UnstyledButton
          key={item.id}
          className={S.PickerItem}
          onClick={() => onAdd(item)}
        >
          <Flex align="flex-start" gap="sm">
            <Icon name="add" c="text-brand" mt={2} />
            <Stack gap={0} miw={0}>
              <Text truncate>{item.name}</Text>
              {item.location && (
                <Flex align="center" gap={4} c="text-secondary" miw={0}>
                  <Icon name={item.location.icon} size={12} />
                  <Text size="xs" c="inherit" truncate>
                    {item.location.name}
                  </Text>
                </Flex>
              )}
            </Stack>
          </Flex>
        </UnstyledButton>
      ))}
    </Stack>
  );
}
