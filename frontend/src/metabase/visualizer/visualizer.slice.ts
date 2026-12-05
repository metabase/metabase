/* eslint-disable @typescript-eslint/no-unsafe-argument, @typescript-eslint/no-unsafe-assignment -- FIXME: any-typed values */
import type { DragEndEvent } from "@dnd-kit/core";
import {
  type PayloadAction,
  createAction,
  createSlice,
} from "@reduxjs/toolkit";
import { shallowEqual } from "react-redux";
import undoable, { combineFilters, includeAction } from "redux-undo";
import _ from "underscore";

import { cardApi } from "metabase/api";
import type { Dispatch, GetState } from "metabase/redux/store";
import type {
  DraggedColumn,
  DraggedItem,
  VisualizerState,
  VisualizerVizDefinitionWithColumns,
  VisualizerVizDefinitionWithColumnsAndPreloadedDatasets,
} from "metabase/redux/store/visualizer";
import { createAsyncThunk, createThunkAction } from "metabase/redux/utils";
import { clone } from "metabase/utils/clone";
import {
  type ComputedVisualizationSettings,
  isCartesianChart,
} from "metabase/viz-core";
import type {
  Card,
  CardId,
  Dataset,
  DatasetColumn,
  VisualizationDisplay,
  VisualizationSettings,
  VisualizerDataSource,
  VisualizerDataSourceId,
  VisualizerDimensionAxis,
  VisualizerDimensionOption,
  VisualizerDimensionOverride,
} from "metabase-types/api";

import {
  getCurrentVisualizerState,
  getVisualizerComputedSettingsForFlatSeries,
  getVisualizerTransformedSeries,
} from "./selectors";
import {
  copyColumn,
  createDataSource,
  createVisualizerColumnReference,
  extractReferencedColumns,
  getColumnVizSettings,
  getDataSourceIdFromNameRef,
  getInitialStateForCardDataSource,
  parseDataSourceId,
} from "./utils";
import { getUpdatedSettingsForDisplay } from "./utils/get-updated-settings-for-display";
import { getVisualizationColumns } from "./utils/get-visualization-columns";
import {
  addColumnToCartesianChart,
  attachRemappedDisplayColumn,
  cartesianDropHandler,
  combineWithCartesianChart,
  maybeImportDimensionsFromOtherDataSources,
  removeBubbleSizeFromCartesianChart,
  removeColumnFromCartesianChart,
} from "./visualizations/cartesian";
import {
  addColumnToFunnel,
  combineWithFunnel,
  funnelDropHandler,
  removeColumnFromFunnel,
} from "./visualizations/funnel";
import {
  addColumnToPieChart,
  combineWithPieChart,
  pieDropHandler,
  removeColumnFromPieChart,
} from "./visualizations/pie";

function getInitialVisualizerHistoryItem(): VisualizerVizDefinitionWithColumns {
  return {
    display: null,
    columns: [],
    columnValuesMapping: {},
    settings: {},
    dimensionOverrides: {},
  };
}

type DimensionOverrides = Partial<
  Record<VisualizerDataSourceId, VisualizerDimensionOverride>
>;

function getBreakoutColumn(dataset: Dataset | null | undefined) {
  return dataset?.data?.cols.find((col) => col.source === "breakout");
}

function getInitialState(): VisualizerState {
  return {
    ...getInitialVisualizerHistoryItem(),

    initialState: getInitialVisualizerHistoryItem(),

    cards: [],
    datasets: {},
    loadingDataSources: {},
    loadingDatasets: {},
    error: null,
    draggedItem: null,
    hoveredItems: null,
  };
}

type InitVisualizerPayload =
  | {
      state?: Partial<VisualizerVizDefinitionWithColumnsAndPreloadedDatasets>;
    }
  | { cardId: CardId };

export const initializeVisualizer = createAsyncThunk(
  "visualizer/initializeVisualizer",
  async (payload: InitVisualizerPayload, { dispatch, getState }) => {
    if ("cardId" in payload) {
      const initState = await initializeFromCard(
        payload.cardId,
        dispatch,
        getState,
      );
      return initState;
    } else {
      return initializeFromState(payload, dispatch);
    }
  },
);

const initializeFromState = async (
  {
    state: initialState = {},
  }: {
    state?: Partial<VisualizerVizDefinitionWithColumnsAndPreloadedDatasets>;
  },
  dispatch: Dispatch,
) => {
  const columnRefs = initialState.columnValuesMapping
    ? extractReferencedColumns(initialState.columnValuesMapping)
    : [];
  const referencedCardIds = columnRefs.map(
    (ref) => parseDataSourceId(ref.sourceId).sourceId,
  );
  const preloadedCardIds = Object.keys(
    initialState.preloadedDatasets ?? {},
  ).map(Number);
  const cardIds = Array.from(
    new Set([...referencedCardIds, ...preloadedCardIds]),
  );
  await Promise.all(
    cardIds
      .map((cardId) => [
        dispatch(fetchCard(cardId)),
        dispatch(
          fetchCardQuery({
            cardId,
            preloadedDatasets: initialState.preloadedDatasets,
            dimensionOverride:
              initialState.dimensionOverrides?.[`card:${cardId}`],
          }),
        ),
      ])
      .flat(),
  );
  return clone(initialState);
};

export const initializeFromCard = async (
  cardId: number,
  dispatch: Dispatch,
  getState: GetState,
) => {
  await Promise.all([
    dispatch(fetchCard(cardId)),
    dispatch(fetchCardQuery({ cardId })),
  ]);
  const { cards, datasets } = getState().visualizer.present;
  const card = cards.find((card) => card.id === cardId);
  const dataset = datasets[`card:${cardId}`];
  if (!card || !dataset) {
    throw new Error(`Card or dataset not found for ID: ${cardId}`);
  }
  return getInitialStateForCardDataSource(card, dataset);
};

export const addDataSource = createAsyncThunk(
  "visualizer/dataImporter/addDataSource",
  async (
    payload:
      | VisualizerDataSourceId
      | {
          id: VisualizerDataSourceId;
          dimensionOverride?: VisualizerDimensionOverride;
        },
    { dispatch, getState },
  ) => {
    const { id, dimensionOverride } =
      typeof payload === "string"
        ? { id: payload, dimensionOverride: undefined }
        : payload;
    const { type, sourceId } = parseDataSourceId(id);

    const state = getCurrentVisualizerState(getState());

    let dataSource: VisualizerDataSource | null = null;
    let dataset: Dataset | null = null;
    let vizSettings: VisualizationSettings | null = null;

    if (type === "card") {
      // TODO handle rejected requests
      const cardAction = await dispatch(fetchCard(sourceId));
      const cardQueryAction = await dispatch(
        fetchCardQuery({ cardId: sourceId, dimensionOverride }),
      );

      // Unjustified type cast. FIXME
      const card = cardAction.payload as Card;
      // Unjustified type cast. FIXME
      dataset = cardQueryAction.payload as Dataset;
      vizSettings = card.visualization_settings || null;

      if (
        !state.display ||
        (card.display === state.display && state.columns.length === 0)
      ) {
        return getInitialStateForCardDataSource(card, dataset);
      }

      dataSource = createDataSource("card", card.id, card.name);
    } else {
      throw new Error(`Unsupported data source type: ${type}`);
    }

    if (!dataSource || !dataset) {
      throw new Error(`Could not get data source or dataset for: ${sourceId}`);
    }

    // Computed settings include all settings with their default values, including derived settings
    const computedSettings =
      getVisualizerComputedSettingsForFlatSeries(getState());

    // When we add a new data source and we want to understand whether it can be combined with the existing data source
    // we only need to look at the data settings such as metrics and dimensions: 'graph.dimensions' and 'graph.metrics' for cartesian charts,
    // 'funnel.metric' and 'funnel.dimension' for funnel charts, etc. If we use full computed settings here, when saving the state
    // we will store all settings with their default values, including derived settings.
    const dataSettings = getColumnVizSettings(state.display);
    const transformedSeries = getVisualizerTransformedSeries(getState());
    const settings = {
      ...transformedSeries[0].card.visualization_settings,
      ..._.pick(computedSettings, dataSettings),
    };

    const dimensionOverrides: DimensionOverrides = {
      ...state.dimensionOverrides,
    };
    if (dimensionOverride) {
      dimensionOverrides[id] = dimensionOverride;
    }

    return maybeCombineDataset(
      {
        ...clone(state),
        settings,
        dimensionOverrides,
      },
      settings,
      dataSource,
      dataset,
      vizSettings,
    );
  },
);

/**
 * After the questions are regrouped, their datasets have new x-axis columns.
 * Points the x-axis mapping of each question at its new column.
 */
function rebindDimensions(
  state: VisualizerState,
  dimensionOverrides: DimensionOverrides,
) {
  const columnValuesMapping = clone(state.columnValuesMapping);
  const settings = clone(state.settings);
  const dimensionNames: string[] = settings["graph.dimensions"] ?? [];
  const reboundSourceIds = new Set<VisualizerDataSourceId>();
  const emptyColumnNames: string[] = [];

  dimensionNames.forEach((name) => {
    const valueSources = (columnValuesMapping[name] ?? []).filter(
      (valueSource) => {
        if (typeof valueSource === "string") {
          return true;
        }
        // A question gets one x-axis column, even if it was grouped by more.
        if (reboundSourceIds.has(valueSource.sourceId)) {
          return false;
        }
        reboundSourceIds.add(valueSource.sourceId);
        const breakout = getBreakoutColumn(
          state.datasets[valueSource.sourceId],
        );
        if (breakout) {
          valueSource.originalName = breakout.name;
        }
        return true;
      },
    );
    if (valueSources.length === 0) {
      emptyColumnNames.push(name);
      delete columnValuesMapping[name];
    } else {
      columnValuesMapping[name] = valueSources;
    }
  });
  settings["graph.dimensions"] = dimensionNames.filter(
    (name) => !emptyColumnNames.includes(name),
  );

  const dataSources = state.cards.map((card) =>
    createDataSource("card", card.id, card.name),
  );
  const columns = getVisualizationColumns(
    { display: state.display, columnValuesMapping, settings },
    state.datasets,
    dataSources,
  );
  return { columns, columnValuesMapping, settings, dimensionOverrides };
}

// Fetches the datasets of `cards` with `overrides`, and then changes the
// datasets and the column mapping together. Otherwise the chart renders a
// regrouped dataset with the old mapping for a moment.
const applyDimensionOverrides = createAsyncThunk(
  "visualizer/applyDimensionOverrides",
  async (
    { cards, overrides }: { cards: Card[]; overrides: DimensionOverrides },
    { dispatch, getState },
  ) => {
    const datasets: Record<VisualizerDataSourceId, Dataset> = {};
    await Promise.all(
      cards.map(async (card) => {
        const { data } = await dispatch(
          cardApi.endpoints.getCardQuery.initiate({
            cardId: card.id,
            parameters: [],
            dimension_override: overrides[`card:${card.id}`],
          }),
        );
        if (data) {
          datasets[`card:${card.id}`] = data;
        }
      }),
    );
    const state = getCurrentVisualizerState(getState());
    dispatch(
      _rebindDimensions({
        ...rebindDimensions(
          { ...state, datasets: { ...state.datasets, ...datasets } },
          overrides,
        ),
        datasets,
      }),
    );
  },
);

/**
 * Makes `axis` the shared x-axis of the visualization. Each question uses a
 * column of the axis category, with a dimension override when it is not its
 * own group-by. A question keeps the column it uses when that column is in the
 * category. The questions that have no column of the category are removed.
 */
export const setVisualizationAxis = createAsyncThunk(
  "visualizer/setVisualizationAxis",
  async (axis: VisualizerDimensionAxis, { dispatch, getState }) => {
    const { cards, dimensionOverrides = {} } =
      getCurrentVisualizerState(getState());
    const preferred = cards.flatMap((card) => {
      const override = dimensionOverrides[`card:${card.id}`];
      return override ? [{ cardId: card.id, override }] : [];
    });
    const { data: options = {} } = await dispatch(
      cardApi.endpoints.getCardDimensionOptions.initiate({
        card_ids: cards.map((card) => card.id),
        axis,
        preferred,
      }),
    );

    const overrides: DimensionOverrides = {};
    const keptCards: Card[] = [];
    cards.forEach((card) => {
      const option = options[card.id];
      const match = option?.supported ? option.axis : undefined;
      if (match?.status === "regroup") {
        overrides[`card:${card.id}`] = match.override;
        keptCards.push(card);
      } else if (match?.status === "match") {
        keptCards.push(card);
      } else {
        dispatch(
          removeDataSource({
            source: createDataSource("card", card.id, card.name),
          }),
        );
      }
    });

    await dispatch(applyDimensionOverrides({ cards: keptCards, overrides }));
  },
);

/**
 * Sets the column that one question uses for the shared x-axis. Without an
 * override, the question uses its own group-by.
 */
export const setSeriesDimension = createAsyncThunk(
  "visualizer/setSeriesDimension",
  async (
    {
      sourceId,
      override,
    }: {
      sourceId: VisualizerDataSourceId;
      override: VisualizerDimensionOverride | undefined;
    },
    { dispatch, getState },
  ) => {
    const { cards, dimensionOverrides = {} } =
      getCurrentVisualizerState(getState());
    const card = cards.find((card) => `card:${card.id}` === sourceId);
    if (!card) {
      return;
    }
    const overrides: DimensionOverrides = { ...dimensionOverrides };
    if (override) {
      overrides[sourceId] = override;
    } else {
      delete overrides[sourceId];
    }
    await dispatch(applyDimensionOverrides({ cards: [card], overrides }));
  },
);

/**
 * PROTOTYPE: turns a chart of one question without an x-axis (a big number,
 * a gauge, a progress bar) into a chart grouped by `column`: a line chart for
 * a time column, a bar chart otherwise. The question gets a dimension
 * override for the column.
 */
export const groupSingleQuestion = createAsyncThunk(
  "visualizer/groupSingleQuestion",
  async (
    { cardId, column }: { cardId: CardId; column: VisualizerDimensionOption },
    { dispatch, getState },
  ) => {
    const override: VisualizerDimensionOverride = {
      fieldId: column.fieldId,
      sourceFieldId: column.sourceFieldId,
      temporalUnit: column.temporal ? (column.temporalUnit ?? "month") : null,
    };
    const { data: dataset } = await dispatch(
      cardApi.endpoints.getCardQuery.initiate({
        cardId,
        parameters: [],
        dimension_override: override,
      }),
    );
    const state = getCurrentVisualizerState(getState());
    const card = state.cards.find((card) => card.id === cardId);
    if (!card || !dataset) {
      throw new Error("The question couldn't be grouped");
    }
    const display: VisualizationDisplay = column.temporal ? "line" : "bar";
    const chart = getInitialStateForCardDataSource(
      { ...card, display },
      dataset,
    );
    dispatch(
      _groupSingleQuestion({
        display,
        columns: chart.columns,
        columnValuesMapping: chart.columnValuesMapping,
        // The chart keeps its title. A number chart shows the question name
        // when it has no title of its own.
        settings: {
          ...chart.settings,
          "card.title": state.settings["card.title"] ?? card.name,
        },
        dimensionOverrides: { [`card:${cardId}`]: override },
        datasets: { [`card:${cardId}`]: dataset },
      }),
    );
  },
);

/**
 * PROTOTYPE: groups the question of a number chart by `column` (see
 * groupSingleQuestion), and then adds the question with `cardId` as a series
 * of the new chart, regrouped onto its x-axis when needed.
 */
export const groupAndAddQuestion = createAsyncThunk(
  "visualizer/groupAndAddQuestion",
  async (
    {
      numberCardId,
      column,
      cardId,
    }: {
      numberCardId: CardId;
      column: VisualizerDimensionOption;
      cardId: CardId;
    },
    { dispatch },
  ) => {
    await dispatch(
      groupSingleQuestion({ cardId: numberCardId, column }),
    ).unwrap();
    const axis: VisualizerDimensionAxis = {
      key: column.categoryKey,
      temporalUnit: column.temporal ? (column.temporalUnit ?? "month") : null,
      fieldId: column.fieldId,
      sourceFieldId: column.sourceFieldId,
      displayName: column.categoryName,
    };
    const { data } = await dispatch(
      cardApi.endpoints.getCardDimensionOptions.initiate({
        card_ids: [cardId],
        axis,
      }),
    );
    const options = data?.[cardId];
    const match = options?.supported ? options.axis : undefined;
    if (!match || match.status === "incompatible") {
      throw new Error("The question can't use the new x-axis");
    }
    await dispatch(
      addDataSource({
        id: `card:${cardId}`,
        dimensionOverride:
          match.status === "regroup" ? match.override : undefined,
      }),
    ).unwrap();
  },
);

export const addColumn = createAsyncThunk(
  "visualizer/addColumn",
  async (
    payload: { column: DatasetColumn; dataSource: VisualizerDataSource },
    { dispatch, getState },
  ) => {
    const settings = getVisualizerComputedSettingsForFlatSeries(getState());
    dispatch(_addColumn({ ...payload, settings }));
  },
);

export const removeColumn = createAsyncThunk(
  "visualizer/removeColumn",
  async (
    payload: { name: string; well?: "bubble" | "all" },
    { dispatch, getState },
  ) => {
    const settings = getVisualizerComputedSettingsForFlatSeries(getState());
    dispatch(_removeColumn({ ...payload, settings }));
  },
);

export const handleDrop = createAsyncThunk(
  "visualizer/handleDrop",
  async (event: DragEndEvent, { dispatch, getState }) => {
    const settings = getVisualizerComputedSettingsForFlatSeries(getState());
    dispatch(_handleDrop({ event, settings }));
  },
);

const fetchCard = createAsyncThunk<Card, CardId>(
  "visualizer/fetchCard",
  async (cardId, { dispatch }) => {
    const result = await dispatch(
      cardApi.endpoints.getCard.initiate({ id: cardId }),
    );
    if (result.data != null) {
      return result.data;
    }
    throw new Error("Failed to fetch card");
  },
);

const fetchCardQuery = createAsyncThunk<
  Dataset,
  {
    cardId: CardId;
    preloadedDatasets?: Record<CardId, Dataset | null | undefined>;
    dimensionOverride?: VisualizerDimensionOverride;
  }
>(
  "visualizer/fetchCardQuery",
  async ({ cardId, preloadedDatasets, dimensionOverride }, { dispatch }) => {
    const dataset = preloadedDatasets?.[cardId];
    if (dataset) {
      return dataset;
    }
    const result = await dispatch(
      cardApi.endpoints.getCardQuery.initiate({
        cardId,
        parameters: [],
        dimension_override: dimensionOverride,
      }),
    );
    if (result.data != null) {
      return result.data;
    }
    throw new Error("Failed to fetch card query");
  },
);

export const undo = createAction("visualizer/undo");
export const redo = createAction("visualizer/redo");

const CLEAR_HISTORY = "visualizer/clearHistory";
const clearHistory = createAction(CLEAR_HISTORY);

export const resetVisualizer = createThunkAction(
  CLEAR_HISTORY,
  () => (dispatch) => {
    dispatch(_resetVisualizer());
    dispatch(clearHistory());
  },
);

const visualizerSlice = createSlice({
  name: "visualizer",
  initialState: getInitialState(),
  reducers: {
    setDisplay: (state, action: PayloadAction<VisualizationDisplay>) => {
      const display = action.payload;

      const updatedSettings = getUpdatedSettingsForDisplay(
        state.columnValuesMapping,
        state.columns,
        state.settings,
        state.display,
        display,
      );

      if (updatedSettings) {
        const { columnValuesMapping, columns, settings } = updatedSettings;
        state.columnValuesMapping = columnValuesMapping;
        state.columns = columns;
        state.settings = settings;
      }

      state.display = display;
    },
    setTitle: (state, action: PayloadAction<string>) => {
      if (!state.settings) {
        state.settings = {};
      }
      state.settings["card.title"] = action.payload;
    },
    updateSettings: (state, action: PayloadAction<VisualizationSettings>) => {
      state.settings = {
        ...state.settings,
        ...action.payload,
      };
    },
    _addColumn: (
      state,
      action: PayloadAction<{
        column: DatasetColumn;
        dataSource: VisualizerDataSource;
        settings: ComputedVisualizationSettings;
      }>,
    ) => {
      const { column: originalColumn, dataSource, settings } = action.payload;

      if (!state.display) {
        return;
      }

      const dataset = state.datasets[dataSource.id];

      const dataSourceMap = Object.fromEntries(
        state.cards.map((card) => {
          const dataSource = createDataSource("card", card.id, card.name);
          return [dataSource.id, dataSource];
        }),
      );

      const columnRef = createVisualizerColumnReference(
        dataSource,
        originalColumn,
        extractReferencedColumns(state.columnValuesMapping),
      );
      const column = copyColumn(
        columnRef.name,
        originalColumn,
        dataSource.name,
        state.columns,
      );

      if (state.display === "funnel") {
        addColumnToFunnel(
          state,
          settings,
          column,
          columnRef,
          // Prevents "Type instantiation is excessively deep" error
          dataset as Dataset,
          dataSource,
        );
        return;
      }

      if (isCartesianChart(state.display)) {
        addColumnToCartesianChart(
          state,
          settings,
          column,
          columnRef,
          dataSource,
        );

        const dimension = state.settings["graph.dimensions"] ?? [];
        const isDimension = dimension.includes(column.name);

        if (isDimension) {
          // Re-attach display column so remapping survives remove + re-add.
          attachRemappedDisplayColumn(
            state,
            columnRef,
            originalColumn,
            // Unjustified type cast. FIXME
            dataset as Dataset,
            dataSource,
          );
        }

        if (isDimension && column.id) {
          // Unjustified type cast. FIXME
          const datasetMap = _.omit(state.datasets, dataSource.id) as Record<
            string,
            Dataset
          >;
          maybeImportDimensionsFromOtherDataSources(
            state,
            settings,
            column,
            datasetMap,
            dataSourceMap,
          );
        }
      } else if (state.display === "pie") {
        addColumnToPieChart(
          state,
          settings,
          dataset.data.cols,
          column,
          columnRef,
        );
      }
    },
    _removeColumn: (
      state,
      action: PayloadAction<{
        name: string;
        settings: ComputedVisualizationSettings;
        well?: "bubble" | "all";
      }>,
    ) => {
      const { name, well, settings } = action.payload;
      if (!state.display) {
        return;
      }

      if (isCartesianChart(state.display)) {
        if (well === "all") {
          removeColumnFromCartesianChart(state, settings, name);
          removeBubbleSizeFromCartesianChart(state, name);
        } else if (well === "bubble") {
          removeBubbleSizeFromCartesianChart(state, name);
        } else {
          removeColumnFromCartesianChart(state, settings, name);
        }
      } else if (state.display === "funnel") {
        removeColumnFromFunnel(state, settings, name);
      } else if (state.display === "pie") {
        removeColumnFromPieChart(state, settings, name);
      }
    },
    _handleDrop: (
      state,
      action: PayloadAction<{
        event: DragEndEvent;
        settings: ComputedVisualizationSettings;
      }>,
    ) => {
      state.draggedItem = null;

      if (!state.display) {
        return;
      }

      const { event, settings } = action.payload;

      if (isCartesianChart(state.display)) {
        cartesianDropHandler(state, settings, event, {
          // Prevents "Type instantiation is excessively deep" error
          datasetMap: state.datasets as Record<VisualizerDataSourceId, Dataset>,
          dataSourceMap: Object.fromEntries(
            state.cards.map((card) => {
              const dataSource = createDataSource("card", card.id, card.name);
              return [dataSource.id, dataSource];
            }),
          ),
        });
      } else if (state.display === "funnel") {
        funnelDropHandler(state, settings, event);
      } else if (state.display === "pie") {
        pieDropHandler(state, settings, event);
      }
    },
    removeDataSource: (
      state,
      action: PayloadAction<{
        source: VisualizerDataSource;
        forget?: boolean;
      }>,
    ) => {
      const { source } = action.payload;
      if (source.type === "card") {
        const cardId = source.sourceId;
        state.cards = state.cards.filter((card) => card.id !== cardId);
      }
      delete state.loadingDataSources[source.id];
      delete state.datasets[source.id];
      delete state.loadingDatasets[source.id];
      if (state.dimensionOverrides) {
        delete state.dimensionOverrides[source.id];
      }

      const isLastDataSource = Object.keys(state.datasets).length === 0;
      if (isLastDataSource) {
        Object.assign(state, getInitialVisualizerHistoryItem());
      } else {
        const columnsToRemove: string[] = [];
        const columnVizSettings = state.display
          ? getColumnVizSettings(state.display)
          : [];

        state.columnValuesMapping = _.mapObject(
          state.columnValuesMapping,
          (valueSources, columnName) => {
            const nextValueSources = valueSources.filter((valueSource) => {
              if (typeof valueSource === "string") {
                const dataSourceId = getDataSourceIdFromNameRef(valueSource);
                return dataSourceId !== source.id;
              }
              return valueSource.sourceId !== source.id;
            });
            if (nextValueSources.length === 0) {
              columnsToRemove.push(columnName);
            }
            return nextValueSources;
          },
        );

        state.columns = state.columns.filter(
          (column) => !columnsToRemove.includes(column.name),
        );
        columnsToRemove.forEach((columName) => {
          delete state.columnValuesMapping[columName];
        });
        columnVizSettings.forEach((setting) => {
          const value = state.settings[setting];
          if (columnsToRemove.includes(value)) {
            delete state.settings[setting];
          } else if (Array.isArray(value)) {
            state.settings[setting] = value.filter(
              (v) => !columnsToRemove.includes(v),
            );
          }
        });
      }
    },
    _rebindDimensions: (
      state,
      action: PayloadAction<
        Pick<
          VisualizerVizDefinitionWithColumns,
          "columns" | "columnValuesMapping" | "settings" | "dimensionOverrides"
        > & { datasets: Record<VisualizerDataSourceId, Dataset> }
      >,
    ) => {
      const {
        columns,
        columnValuesMapping,
        settings,
        dimensionOverrides,
        datasets,
      } = action.payload;
      Object.assign(state.datasets, datasets);
      state.columns = columns;
      state.columnValuesMapping = columnValuesMapping;
      state.settings = settings;
      state.dimensionOverrides = dimensionOverrides;
    },
    _groupSingleQuestion: (
      state,
      action: PayloadAction<
        Pick<
          VisualizerVizDefinitionWithColumns,
          | "display"
          | "columns"
          | "columnValuesMapping"
          | "settings"
          | "dimensionOverrides"
        > & { datasets: Record<VisualizerDataSourceId, Dataset> }
      >,
    ) => {
      const { datasets, ...visualization } = action.payload;
      Object.assign(state.datasets, datasets);
      Object.assign(state, visualization);
    },
    setDraggedItem: (state, action: PayloadAction<DraggedItem | null>) => {
      state.draggedItem = action.payload;
    },
    setHoveredItems: (state, action: PayloadAction<DraggedColumn[] | null>) => {
      state.hoveredItems = action.payload;
    },
    _resetVisualizer: (state) => {
      Object.assign(state, getInitialState());
    },
  },
  extraReducers: (builder) => {
    builder
      .addCase(initializeVisualizer.fulfilled, (state, action) => {
        const initialState = action.payload;
        if (initialState) {
          state.initialState = {
            ...getInitialVisualizerHistoryItem(),
            ...initialState,
          };
        }
        Object.assign(state, initialState);
      })
      .addCase(addDataSource.fulfilled, (state, action) => {
        const nextState = action.payload;
        if (nextState) {
          state.display = nextState.display;
          state.columns = clone(nextState.columns);
          state.columnValuesMapping = clone(nextState.columnValuesMapping);
          state.settings = clone(nextState.settings);
          state.dimensionOverrides = clone(nextState.dimensionOverrides ?? {});
        }
      })
      .addCase(fetchCard.pending, (state, action) => {
        const cardId = action.meta.arg;
        state.loadingDataSources[`card:${cardId}`] = true;
        state.error = null;
      })
      .addCase(fetchCard.fulfilled, (state, action: PayloadAction<Card>) => {
        const card = action.payload;
        const index = state.cards.findIndex((c) => c.id === card.id);

        // `any` prevents the "Type instantiation is excessively deep" error
        if (index !== -1) {
          // Unjustified type cast. FIXME
          state.cards[index] = card as any;
        } else {
          // Unjustified type cast. FIXME
          state.cards.push(card as any);
        }

        state.loadingDataSources[`card:${card.id}`] = false;
      })
      .addCase(fetchCard.rejected, (state, action) => {
        const cardId = action.meta.arg;
        if (cardId) {
          state.loadingDataSources[`card:${cardId}`] = false;
        }
        state.error = action.error.message || "Failed to fetch card";
      })
      .addCase(fetchCardQuery.pending, (state, action) => {
        const { cardId } = action.meta.arg;
        state.loadingDatasets[`card:${cardId}`] = true;
        state.error = null;
      })
      .addCase(
        fetchCardQuery.fulfilled,
        (
          state,
          action: { payload: Dataset; meta: { arg: { cardId: CardId } } },
        ) => {
          const { cardId } = action.meta.arg;
          const dataset = action.payload;

          // `any` prevents the "Type instantiation is excessively deep" error
          state.datasets[`card:${cardId}`] = dataset as any;

          state.loadingDatasets[`card:${cardId}`] = false;
        },
      )
      .addCase(fetchCardQuery.rejected, (state, action) => {
        const { cardId } = action.meta.arg;
        if (cardId) {
          state.loadingDatasets[`card:${cardId}`] = false;
        }
        state.error = action.error.message || "Failed to fetch card query";
      });
  },
});

function maybeCombineDataset(
  state: VisualizerVizDefinitionWithColumns,
  settings: ComputedVisualizationSettings,
  dataSource: VisualizerDataSource,
  dataset: Dataset,
  vizSettings: VisualizationSettings | null,
) {
  if (!state.display) {
    return;
  }

  if (isCartesianChart(state.display)) {
    combineWithCartesianChart(
      state,
      settings,
      dataset,
      dataSource,
      vizSettings,
    );
  }

  if (state.display === "pie") {
    combineWithPieChart(state, settings, dataset, dataSource);
  }

  if (state.display === "funnel") {
    combineWithFunnel(state, settings, dataset, dataSource);
  }

  return state;
}

const {
  _addColumn,
  _handleDrop,
  _removeColumn,
  _resetVisualizer,
  _rebindDimensions,
  _groupSingleQuestion,
} = visualizerSlice.actions;

export const {
  setTitle,
  updateSettings,
  removeDataSource,
  setDisplay,
  setDraggedItem,
  setHoveredItems,
} = visualizerSlice.actions;

export const reducer = undoable(visualizerSlice.reducer, {
  filter: combineFilters(
    includeAction([
      initializeVisualizer.fulfilled.type,
      _addColumn.type,
      setTitle.type,
      updateSettings.type,
      _removeColumn.type,
      setDisplay.type,
      _handleDrop.type,
      removeDataSource.type,
      addDataSource.fulfilled.type,
      _rebindDimensions.type,
      _groupSingleQuestion.type,
    ]),
    (action, nextState, { present }) => {
      const payload = action.payload;
      if (
        payload != null &&
        typeof payload === "object" &&
        "forget" in payload &&
        payload.forget === true
      ) {
        return false;
      }
      if (action.type !== _handleDrop.type) {
        return true;
      }
      // Prevents history items from being added when dropping an item has no effect on the rest of the visualizer state
      // or when hovered items change — because we don't want to add history items when hovering over items
      const keysToIgnore: (keyof VisualizerState)[] = [
        "draggedItem",
        "hoveredItems",
      ];
      return !shallowEqual(
        _.omit(nextState, keysToIgnore),
        _.omit(present, keysToIgnore),
      );
    },
  ),
  undoType: undo.type,
  redoType: redo.type,
  clearHistoryType: CLEAR_HISTORY,
  ignoreInitialState: true,
});
