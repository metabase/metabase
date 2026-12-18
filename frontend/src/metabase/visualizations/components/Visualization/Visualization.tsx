/* eslint-disable @typescript-eslint/no-unsafe-assignment, @typescript-eslint/no-unsafe-call -- FIXME: any-typed values */
/* eslint-disable complexity */
import cx from "classnames";
import React, {
  type CSSProperties,
  type ComponentType,
  type ErrorInfo,
  type JSX,
  PureComponent,
  type ReactNode,
  type Ref,
  Suspense,
  forwardRef,
} from "react";
import { t } from "ttag";
import _ from "underscore";

import ErrorBoundary from "metabase/common/components/ErrorBoundary";
import { SmallGenericError } from "metabase/common/components/ErrorPages";
import { ExplicitSize } from "metabase/common/components/ExplicitSize";
import type { ContentTranslationFunction } from "metabase/content-translation/types";
import CS from "metabase/css/core/index.css";
import { isEmbeddingSdk } from "metabase/embedding-sdk/config";
import type { CardQuestionBuilder } from "metabase/metadata-store";
import { selectQuestionFromCardBuilder } from "metabase/metadata-store";
import { PLUGIN_CUSTOM_VIZ } from "metabase/plugins";
import { connect } from "metabase/redux";
import { getIsDownloadingToImage } from "metabase/redux/downloads";
import type { Dispatch, State } from "metabase/redux/store";
import type { Path } from "metabase/router";
import { getTokenFeature } from "metabase/settings";
import { getFont } from "metabase/styled-components/selectors";
import { Box, Flex, type IconProps, Stack } from "metabase/ui";
import { isQuestionCard } from "metabase/utils/dashboard";
import { formatNumber } from "metabase/utils/formatting";
import { memoize } from "metabase/utils/memoize";
import { getVisualizationComponent } from "metabase/visualizations";
import ChartCaption from "metabase/visualizations/components/ChartCaption";
import ChartTooltip from "metabase/visualizations/components/ChartTooltip";
import { ConnectedClickActionsPopover } from "metabase/visualizations/components/ClickActions";
import { getScalarSizeTier } from "metabase/visualizations/components/ScalarValue/sizing";
import { performDefaultAction } from "metabase/visualizations/lib/action";
import { hasNoResults } from "metabase/visualizations/lib/no-results";
import {
  type CardSlownessStatus,
  type ClickActionsMode,
  type ClickObject,
  type OnBrush,
  type OnOpenChartSettings,
  type OnUpdateGoalWarning,
  type OnUpdateVisualizationSettings,
  type VisualizationPassThroughProps,
  isRegularClickAction,
} from "metabase/visualizations/types";
import {
  ChartSettingsError,
  type HighlightedObject,
  type HoveredObject,
  MinRowsError,
  type VisualizationDefinition,
  type VisualizationGridSize,
  extractRemappings,
  getCardKey,
  getComputedSettingsForSeries,
  getVisualizationTransformed,
  isSameSeries,
  prefetchVisualizationComponent,
} from "metabase/viz-core";
import type Question from "metabase-lib/v1/Question";
import type {
  CardId,
  Dashboard,
  DashboardCard,
  IconName,
  RawSeries,
  Series,
  SeriesCard,
  SingleSeries,
  TimelineEvent,
  TimelineEventsVisibility,
  VirtualCard,
  VisualizationSettings,
} from "metabase-types/api";
import { isCardDisplayType } from "metabase-types/api";
import { isVisualizerDashboardCard } from "metabase-types/guards/dashboard";

import { EmptyVizState } from "../EmptyVizState";

import ChartSettingsErrorButton from "./ChartSettingsErrorButton";
import { ErrorView } from "./ErrorView";
import LoadingView, { type LoadingViewProps } from "./LoadingView";
import { DashCardCrossfade } from "./LoadingView/DashCardCrossfade";
import { DashCardLoadingView } from "./LoadingView/DashCardLoadingView";
import NoResultsView from "./NoResultsView";
import { VisualizationRenderedWrapper } from "./VisualizationRenderedWrapper";
import { VisualizationRunningState } from "./VisualizationRunningState";
import { Watermark } from "./Watermark";

type StateDispatchProps = {
  dispatch: Dispatch;
};

type StateProps = {
  buildQuestion: CardQuestionBuilder;
  hasDevWatermark: boolean;
  fontFamily: string;
  isEmbeddingSdk: boolean;
  isDownloadingToImage: boolean;
};

type ForwardedRefProps = {
  forwardedRef: Ref<HTMLDivElement>;
};

type OnChangeCardAndRunOpts = {
  nextCard: SeriesCard;
  previousCard: SeriesCard;
  objectId?: number;
  drillName?: string;
};

type VisualizationRawSeries = (
  | SingleSeries
  | {
      card: SeriesCard | VirtualCard;
    }
)[];

type VisualizationOwnProps = {
  actionButtons?: ReactNode | null;
  cardLevelFilters?: ReactNode | null;
  className?: string;
  dashboard?: Dashboard;
  dashcard?: DashboardCard;
  error?: ReactNode;
  errorIcon?: IconName;
  errorMessageOverride?: string;
  expectedDuration?: number;
  getExtraDataForClick?: (
    clicked: ClickObject | null,
  ) => Record<string, unknown>;
  getHref?: () => string | undefined;
  getCardHref?: (nextCard: SeriesCard) => string | undefined;
  gridSize?: VisualizationGridSize;
  gridUnit?: number;
  handleVisualizationClick?: (clicked: ClickObject | null) => void;
  highlighted?: HighlightedObject | null;
  headerIcon?: IconProps;
  width?: number | null;
  height?: number | null;
  isAction?: boolean;
  isDashboard?: boolean;
  isDocument?: boolean;
  isMetricsViewer?: boolean;
  isMobile?: boolean;
  isRawTable?: boolean;
  isRunning?: boolean;
  isShowingSummarySidebar?: boolean;
  isSlow?: CardSlownessStatus;
  isVisible?: boolean;
  isVisualizer?: boolean;
  scrollToLastColumn?: boolean;
  renderLoadingView?: (props: LoadingViewProps) => JSX.Element | null;
  /** Shown while a custom viz plugin loads. Documents supply their card-embed loading view here. */
  customVizLoadingView?: ReactNode;
  mode?: ClickActionsMode;
  editSummary?: () => void;
  rawSeries?: VisualizationRawSeries;
  visualizerRawSeries?: RawSeries;
  replacementContent?: JSX.Element | null;
  selectedTimelineEventIds?: number[];
  settings?: VisualizationSettings;
  showTitle?: boolean;
  showWarnings?: boolean;
  hideLegend?: boolean;
  style?: CSSProperties;
  timelineEvents?: TimelineEvent[];
  timelineEventsVisibility?: TimelineEventsVisibility;
  onTimelineEventsShown?: () => void;
  onTimelineEventsEnabledChange?: (isEnabled: boolean) => void;
  tc?: ContentTranslationFunction;
  zoomedRowIndex?: number;
  onZoomRow?: (rowIndex: number) => void;
  onOpenChartSettings?: OnOpenChartSettings;
  onChangeCardAndRun?: ((opts: OnChangeCardAndRunOpts) => void) | null;
  onBrush?: OnBrush | null;
  onHeaderColumnReorder?: (columnIndex: number) => void;
  onChangeLocation?: (location: Location) => void;
  onUpdateQuestion?: (question: Question) => void;
  onUpdateVisualizationSettings?: OnUpdateVisualizationSettings;
  onUpdateWarnings?: (warnings: string[]) => void;
  onUpdateGoalWarning?: OnUpdateGoalWarning;
  onVisualizationRendered?: (series: Series) => void;
  onSameOriginNavigation?: (location: Partial<Path>) => void;
  /** When true, internal click behaviors (dashboard/question links) are preserved */
  enableEntityNavigation?: boolean;
} & VisualizationPassThroughProps;

type VisualizationProps = StateDispatchProps &
  StateProps &
  ForwardedRefProps &
  VisualizationOwnProps;

type VisualizationState = {
  clicked: ClickObject | null;
  computedSettings: Record<string, string>;
  error: ReactNode;
  genericError: ErrorInfo | null;
  getHref: (() => string) | undefined;
  hovered: HoveredObject | null;
  series: Series | null;
  visualization: VisualizationDefinition | null;
  warnings: string[];
  _lastProps?: VisualizationProps;
  isNativeView: boolean;
};

const mapStateToProps = (state: State): StateProps => ({
  buildQuestion: selectQuestionFromCardBuilder(state),
  hasDevWatermark: getTokenFeature(state, "development_mode"),
  fontFamily: getFont(state),
  isEmbeddingSdk: isEmbeddingSdk(),
  isDownloadingToImage: getIsDownloadingToImage(state),
});

const SMALL_CARD_WIDTH_THRESHOLD = 150;

const isLoading = (series: Series | null) => {
  return !(
    series &&
    series.length > 0 &&
    _.every(
      series,
      (s) => !!s.data || _.isObject(s.card.visualization_settings.virtual_card),
    )
  );
};

const deriveStateFromProps = (props: VisualizationProps) => {
  const rawSeriesArray = props.rawSeries || [];
  const firstSeries = rawSeriesArray[0];
  const firstCols =
    firstSeries != null && "data" in firstSeries
      ? (firstSeries.data?.cols ?? [])
      : [];
  const isNativeView =
    props.queryBuilderMode === "view" &&
    firstCols.some((col) => col.source === "native");

  const transformed = props.rawSeries
    ? getVisualizationTransformed(
        // Unjustified type cast. FIXME
        extractRemappings(props.rawSeries as RawSeries),
      )
    : null;

  const series = transformed?.series ?? null;

  const computedSettings = !isLoading(series)
    ? getComputedSettingsForSeries(series, {
        enableEntityNavigation: props.enableEntityNavigation,
      })
    : {};

  return {
    series,
    computedSettings,
    visualization: transformed?.visualization,
    isNativeView,
  };
};

class Visualization extends PureComponent<
  VisualizationProps,
  VisualizationState
> {
  private _resetHoverTimer: number | null = null;

  static defaultProps = {
    height: 0,
    isAction: false,
    isDashboard: false,
    isDocument: false,
    isEditing: false,
    isEmbeddingSdk: false,
    isFullscreen: false,
    isMetricsViewer: false,
    isPreviewing: false,
    isQueryBuilder: false,
    isSettings: false,
    showTitle: false,
    width: 0,
    // prefer passing in a function that doesn't cause the application to reload
    onChangeLocation: (location: Location) => {
      // Unjustified type cast. FIXME
      window.location = location as any;
    },
  };

  constructor(props: VisualizationProps) {
    super(props);

    this.state = {
      clicked: null,
      computedSettings: {},
      error: null,
      genericError: null,
      getHref: undefined,
      hovered: null,
      series: null,
      visualization: null,
      warnings: [],
      isNativeView: false,
    };
  }

  static getDerivedStateFromProps(
    props: VisualizationProps,
    state: VisualizationState,
  ) {
    // When these props has changed, we need to re-derive the state.
    // getDerivedStateFromProps does not have access to the last props, so
    if (
      !isSameSeries(props.rawSeries, state._lastProps?.rawSeries) ||
      !_.isEqual(props.settings, state._lastProps?.settings) ||
      !_.isEqual(props.timelineEvents, state._lastProps?.timelineEvents) ||
      !_.isEqual(
        props.selectedTimelineEventIds,
        state._lastProps?.selectedTimelineEventIds,
      ) ||
      props.enableEntityNavigation !== state._lastProps?.enableEntityNavigation
    ) {
      return {
        ...deriveStateFromProps(props),

        // Reset the state to its initial values when these props have changed
        hovered: null,
        error: null,
        genericError: null,
        warnings: [],

        // Store last properties to compare with the next call
        _lastProps: _.pick(props, [
          "rawSeries",
          "settings",
          "timelineEvents",
          "selectedTimelineEventIds",
          "enableEntityNavigation",
        ]),
      };
    }

    // Do not alter the state if the above props have not changed
    return null;
  }

  componentDidUpdate(
    prevProps: VisualizationProps,
    prevState: VisualizationState,
  ) {
    if (
      !_.isEqual(this.getWarnings(prevProps, prevState), this.getWarnings())
    ) {
      this.updateWarnings();
    }
    if (prevState.visualization !== this.state.visualization) {
      this.prefetchVisualizationComponent();
    }
  }

  componentDidMount() {
    this.updateWarnings();
    this.prefetchVisualizationComponent();
  }

  // Charts are loaded on demand. Start the download as the card mounts, while
  // its data query is still in flight, rather than once the data is ready. A
  // chart that uses echarts pulls the library in with its own chunk.
  prefetchVisualizationComponent() {
    const { visualization } = this.state;
    if (visualization) {
      prefetchVisualizationComponent(visualization.identifier);
    }
  }

  componentDidCatch(error: Error, info: ErrorInfo) {
    console.error("Error caught in <Visualization>", error, info);
    this.setState({
      error: "An error occurred displaying this visualization.",
    });
  }

  getWarnings(props: VisualizationProps = this.props, state = this.state) {
    const { rawSeries = [] } = props;

    let warnings = state.warnings || [];
    if (
      state.series &&
      state.series[0].card.display !== "table" &&
      state.series[0].card.display !== "list"
    ) {
      warnings = warnings.concat(
        rawSeries
          .filter(
            (s): s is SingleSeries =>
              "data" in s && s.data && s.data.rows_truncated != null,
          )
          .map(
            (s) =>
              t`Data truncated to ${formatNumber(s.data.rows_truncated)} rows.`,
          ),
      );
    }
    return warnings;
  }

  updateWarnings() {
    if (this.props.onUpdateWarnings) {
      this.props.onUpdateWarnings(this.getWarnings() || []);
    }
  }

  handleHoverChange = (hovered: HoveredObject | null | undefined) => {
    if (hovered) {
      this.setState({ hovered });
      // If we previously set a timeout for clearing the hover clear it now since we received
      // a new hover.
      if (this._resetHoverTimer !== null) {
        clearTimeout(this._resetHoverTimer);
        this._resetHoverTimer = null;
      }
    } else {
      // When resetting the hover wait in case we're simply transitioning from one
      // element to another. This allows visualizations to use mouseleave events etc.
      this._resetHoverTimer = window.setTimeout(() => {
        this.setState({ hovered: null });
        this._resetHoverTimer = null;
      }, 0);
    }
  };

  // Memoized per instance. The cache keys on the arguments, and the object
  // ones are held weakly, so entries go when the click context does.
  private _getClickActionsCached = memoize(
    (
      clickedObject: ClickObject | null | undefined,
      mode: ClickActionsMode | undefined,
      computedSettings: Record<string, string>,
      dashcard: DashboardCard | undefined,
      buildQuestion: CardQuestionBuilder,
      rawSeries: VisualizationRawSeries = [],
      visualizerRawSeries: RawSeries = [],
      isRawTable = false,
      getExtraDataForClick: (
        clicked: ClickObject | null,
      ) => Record<string, unknown> = () => ({}),
      transformClickObject?: (clicked: ClickObject) => ClickObject,
    ) => {
      if (!clickedObject) {
        return [];
      }

      const clicked = transformClickObject
        ? transformClickObject(clickedObject)
        : clickedObject;

      const card = Visualization.findCardById(
        clicked.cardId,
        dashcard,
        rawSeries,
        visualizerRawSeries,
      );
      if (!isQuestionCard(card)) {
        return [];
      }
      const question = buildQuestion(card);

      return mode
        ? mode.actionsForClick(
            {
              ...clicked,
              extraData: {
                ...getExtraDataForClick(clicked),
                isRawTable,
              },
            },
            { question, settings: computedSettings },
          )
        : [];
    },
  );

  getClickActions(clickedObject?: ClickObject | null) {
    const {
      mode,
      dashcard,
      buildQuestion,
      rawSeries,
      visualizerRawSeries,
      isRawTable,
      getExtraDataForClick,
      transformClickObject,
    } = this.props;

    const { computedSettings } = this.state;

    return this._getClickActionsCached(
      clickedObject,
      mode,
      computedSettings,
      dashcard,
      buildQuestion,
      rawSeries,
      visualizerRawSeries,
      isRawTable,
      getExtraDataForClick,
      transformClickObject,
    );
  }

  private static findCardById(
    cardId?: CardId | null,
    dashcard?: DashboardCard,
    rawSeries: VisualizationRawSeries = [],
    visualizerRawSeries: RawSeries = [],
  ) {
    const isVisualizerDashCard = isVisualizerDashboardCard(dashcard);
    const lookupSeries = isVisualizerDashCard ? visualizerRawSeries : rawSeries;
    return (
      lookupSeries.find((series) => series.card.id === cardId)?.card ??
      lookupSeries[0].card
    );
  }

  getNormalizedSizes = () => {
    const { width, height } = this.props;

    return {
      width: width ?? 0,
      height: height ?? 0,
    };
  };

  visualizationIsClickable = (clicked: ClickObject | null) => {
    if (!clicked) {
      return false;
    }

    try {
      return this.getClickActions(clicked).length > 0;
    } catch (e) {
      console.warn(e);
      return false;
    }
  };

  handleVisualizationClick = (clicked: ClickObject | null) => {
    const { handleVisualizationClick } = this.props;

    if (typeof handleVisualizationClick === "function") {
      handleVisualizationClick(clicked);
      return;
    }

    const didPerformDefaultAction = performDefaultAction(
      this.getClickActions(clicked),
      {
        dispatch: this.props.dispatch,
        onChangeCardAndRun: this.handleOnChangeCardAndRun,
        onSameOriginNavigation: this.props.onSameOriginNavigation,
      },
    );

    if (didPerformDefaultAction) {
      return;
    }

    // needs to be delayed so we don't clear it when switching from one drill through to another
    setTimeout(() => {
      this.setState({ clicked });
    }, 100);
  };

  // Add the underlying card of current series to onChangeCardAndRun if available
  handleOnChangeCardAndRun = ({
    nextCard,
    objectId,
    drillName,
  }: Pick<OnChangeCardAndRunOpts, "nextCard" | "objectId" | "drillName">) => {
    const { dashcard, rawSeries, visualizerRawSeries, onChangeCardAndRun } =
      this.props;

    const previousCard = Visualization.findCardById(
      nextCard?.id,
      dashcard,
      rawSeries,
      visualizerRawSeries,
    );

    if (isQuestionCard(previousCard)) {
      onChangeCardAndRun?.({
        previousCard,
        nextCard,
        objectId,
        drillName,
      });
    }
  };

  onRender = ({ warnings = [] }: { warnings?: string[] } = {}) => {
    const currentWarnings = this.state.warnings;
    if (!_.isEqual(currentWarnings, warnings)) {
      // using requestAnimationFrame to avoid setting state in render
      requestAnimationFrame(() => this.setState({ warnings }));
    }
  };

  onRenderError = (error: string | undefined) => {
    console.error(error);
    this.setState({ error });
  };

  onErrorBoundaryError = (genericError: ErrorInfo) => {
    this.setState({ genericError });
  };

  hideActions = () => {
    if (this.state.clicked !== null) {
      this.setState({ clicked: null });
    }
  };

  handleVisualizationRendered = () => {
    const { series } = this.state;
    if (series) {
      this.props.onVisualizationRendered?.(series);
    }
  };

  render() {
    const {
      actionButtons,
      cardLevelFilters,
      canToggleSeriesVisibility,
      className,
      dashboard,
      dashcard,
      dispatch,
      errorIcon,
      errorMessageOverride,
      expectedDuration,
      fontFamily,
      getExtraDataForClick,
      getHref,
      getCardHref,
      hasColumnReordering,
      hasDevWatermark,
      headerIcon,
      highlighted,
      isAction,
      isDashboard,
      isDocument,
      isEditing,
      isEmbeddingSdk,
      isFullscreen,
      isMetricsViewer,
      isMobile,
      isObjectDetail,
      isPreviewing,
      isRawTable,
      isQueryBuilder,
      isStandaloneQuestion,
      isRunning,
      isSettings,
      isShowingDetailsOnlyColumns,
      isShowingSummarySidebar,
      isSlow,
      isVisualizer,
      isDownloadingToImage,
      mode,
      editSummary,
      queryBuilderMode,
      rawSeries = [],
      isSelectable,
      rowChecked,
      onAllSelectClick,
      onRowSelectClick,
      isSortable,
      sorting,
      onSortingChange,
      visualizerRawSeries,
      renderEmptyMessage,
      renderLoadingView = LoadingView,
      renderTableHeader,
      replacementContent,
      scrollToColumn,
      scrollToLastColumn,
      selectedTimelineEventIds,
      showAllLegendItems,
      hideLegend,
      showTitle,
      style,
      tableHeaderHeight,
      timelineEvents,
      timelineEventsVisibility,
      totalNumGridCols,
      onDeselectTimelineEvents,
      onOpenChartSettings,
      onOpenTimelines,
      onSelectTimelineEvents,
      onSeeAllEvents,
      onTimelineEventsShown,
      onTimelineEventsEnabledChange,
      onTogglePreviewing,
      onUpdateVisualizationSettings = () => {},
      onUpdateWarnings,
      onUpdateGoalWarning,
      titleMenuItems,
      zoomedRowIndex,
      onZoomRow,
      tableFooterExtraButtons,
    } = this.props;
    const { width, height } = this.getNormalizedSizes();

    const { genericError, visualization, isNativeView } = this.state;
    // Only resolved when there is a visualization: passing null would fall back
    // to the default and build its lazy wrapper for a card that then errors.
    const CardVisualization = visualization
      ? getVisualizationComponent(visualization.identifier)
      : undefined;
    const small = width < SMALL_CARD_WIDTH_THRESHOLD;

    // these may be overridden below
    let { series, hovered, clicked } = this.state;

    const clickActions = this.getClickActions(clicked);
    const regularClickActions = clickActions.filter(isRegularClickAction);

    // disable hover when click action is active
    if (clickActions.length > 0) {
      hovered = null;
    }

    // disable hover when exporting chart as an image (png download)
    if (isDownloadingToImage) {
      hovered = null;
    }

    let error = this.props.error || this.state.error;
    let noResults = false;
    let isPlaceholder = false;
    const loading = isLoading(series);
    const firstCardDisplay = rawSeries[0]?.card?.display;
    const loadingDisplay = isCardDisplayType(firstCardDisplay)
      ? firstCardDisplay
      : undefined;

    // don't try to load settings unless data is loaded
    const settings = this.props.settings || this.state.computedSettings;

    if (!loading && !error) {
      if (!visualization || !CardVisualization) {
        error = t`Could not find visualization`;
      } else {
        try {
          if (visualization.checkRenderable && series) {
            visualization.checkRenderable(series, settings);
          }
        } catch (e: unknown) {
          error =
            // Unjustified type cast. FIXME
            (e as Error).message ||
            t`Could not display this chart with this data.`;
          if (
            e instanceof ChartSettingsError &&
            visualization?.hasEmptyState &&
            !isDashboard &&
            !isMetricsViewer &&
            // For the SDK the EmptyVizState component in some cases (a small container) looks really weird,
            // so at least temporarily we don't display it when rendered in the SDK.
            !isEmbeddingSdk
          ) {
            // hide the error and display the empty state instead
            error = null;
            isPlaceholder = true;
          } else if (e instanceof ChartSettingsError && onOpenChartSettings) {
            error = (
              <ChartSettingsErrorButton
                message={error}
                buttonLabel={e.buttonText}
                onClick={() =>
                  onOpenChartSettings({ initialChartSettings: e.initial })
                }
              />
            );
          } else if (e instanceof MinRowsError) {
            noResults = true;
          }
        }
      }
    }

    if (!error && !genericError && series) {
      noResults = _.every(series, (s) => s && s.data && hasNoResults(s.data));
    }

    const extra = (
      <Flex component="span" align="center">
        {actionButtons}
      </Flex>
    );
    const cardLevelFiltersOffset = getScalarSizeTier(width, height).menuOffset;

    let { gridSize, gridUnit } = this.props;
    if (
      !gridSize &&
      gridUnit &&
      // Check that width/height are set. If they're not, we want to pass
      // undefined rather than {width: 0, height: 0}. Passing 0 will hide axes.
      width != null &&
      height != null
    ) {
      gridSize = {
        width: Math.round(width / (gridUnit * 4)),
        height: Math.round(height / (gridUnit * 3)),
      };
    }

    const isVisualizerDashCard = isVisualizerDashboardCard(dashcard);

    const title = settings["card.title"];
    const hasHeaderContent = title || extra;
    const isHeaderEnabled = !(visualization && visualization.noHeader);
    const isLoadingHeaderEnabled = !(
      visualization && visualization.noLoadingHeader
    );

    const hasHeader =
      (showTitle &&
        hasHeaderContent &&
        ((loading && isLoadingHeaderEnabled) ||
          error ||
          noResults ||
          isHeaderEnabled)) ||
      (replacementContent && (dashcard?.size_y !== 1 || isMobile) && !isAction);

    // We can't navigate a user to a particular card from a visualizer viz,
    // so title selection is disabled in this case
    const canSelectTitle =
      this.props.onChangeCardAndRun &&
      !replacementContent &&
      (!isVisualizerDashCard || React.Children.count(titleMenuItems) === 1);

    const isNoResultsShown = (isDashboard || isMetricsViewer) && noResults;
    const isErrorShown = error && !isRunning;
    // Dashboard cards keep their loading view out of the states below, so
    // DashCardCrossfade can crossfade from it into whichever comes next
    const isLoadingViewShown =
      !!loading &&
      !replacementContent &&
      !isNoResultsShown &&
      !isErrorShown &&
      !genericError;

    const header = hasHeader ? (
      <Box pt="0.625rem" px="sm" pb="xs" flex="0 0 auto">
        <ChartCaption
          series={series}
          visualizerRawSeries={visualizerRawSeries}
          settings={settings}
          icon={headerIcon}
          actionButtons={extra}
          hasInfoTooltip={!isDashboard || !isEditing}
          titleMenuItems={titleMenuItems}
          width={width}
          getHref={getHref}
          // The title shows while the card loads, but its question URL is
          // built from what the card has loaded
          isHrefPending={!!loading}
          onChangeCardAndRun={
            canSelectTitle ? this.handleOnChangeCardAndRun : null
          }
        />
      </Box>
    ) : null;

    return (
      <ErrorBoundary
        onError={this.onErrorBoundaryError}
        ref={this.props.forwardedRef}
      >
        <Stack
          // A class, not h="100%": callers override the height through style
          className={cx(CS.fullHeight, className)}
          style={style}
          gap={0}
          data-testid="visualization-root"
          // `getUiName` should be defined (and is a required field on the TS type), but because we have javascript
          // files about visualizations, it's best if we don't risk crashing the app, hence the `?.()`
          data-viz-ui-name={visualization?.getUiName?.()}
          ref={this.props.forwardedRef}
        >
          {cardLevelFilters && !replacementContent && (
            <Box pos="relative" h={0} flex="0 0 auto">
              <Box
                pos="absolute"
                top={cardLevelFiltersOffset.top}
                left={cardLevelFiltersOffset.right}
                style={{ zIndex: 1 }}
                data-testid="card-level-filters"
              >
                {cardLevelFilters}
              </Box>
            </Box>
          )}
          <DashCardCrossfade
            enabled={!!isDashboard}
            loading={isLoadingViewShown}
            header={header}
            loadingView={renderLoadingView({
              expectedDuration,
              isSlow,
              display: loadingDisplay,
            })}
          >
            {replacementContent ? (
              replacementContent
            ) : isNoResultsShown ? (
              <NoResultsView isSmall={small} />
            ) : isErrorShown ? (
              <ErrorView
                error={errorMessageOverride ?? error}
                icon={errorIcon}
                isSmall={small}
              />
            ) : genericError ? (
              <SmallGenericError bordered={false} />
            ) : loading && !isDashboard ? (
              renderLoadingView({
                expectedDuration,
                isSlow,
                display: loadingDisplay,
              })
            ) : isPlaceholder ? (
              <EmptyVizState
                chartType={visualization?.identifier}
                isSummarizeSidebarOpen={isShowingSummarySidebar}
                editSummary={isDashboard ? undefined : editSummary}
                isNativeView={isNativeView}
              />
            ) : (
              series &&
              CardVisualization && (
                <div
                  data-card-key={getCardKey(series[0].card?.id)}
                  className={cx(CS.flex, CS.flexColumn, CS.flexFull)}
                  style={{ position: hasDevWatermark ? "relative" : undefined }}
                >
                  {/* The same view the card shows while its data loads, so a
                    chunk that arrives after the data does not swap one
                    loading state for a different one. */}
                  <Suspense
                    fallback={renderLoadingView({
                      expectedDuration,
                      isSlow,
                      display: loadingDisplay,
                    })}
                  >
                    <VisualizationRenderedWrapper
                      onRendered={this.handleVisualizationRendered}
                    >
                      <CardVisualization
                        actionButtons={actionButtons}
                        // NOTE: CardVisualization class used as a selector for tests
                        className={cx(
                          "CardVisualization",
                          CS.flexFull,
                          CS.flexBasisNone,
                        )}
                        card={series[0].card} // convenience for single-series visualizations
                        canToggleSeriesVisibility={canToggleSeriesVisibility}
                        clicked={clicked}
                        data={series[0].data} // convenience for single-series visualizations
                        dashboard={dashboard}
                        dashcard={dashcard}
                        dispatch={dispatch}
                        errorIcon={errorIcon}
                        fontFamily={fontFamily}
                        getExtraDataForClick={getExtraDataForClick}
                        getHref={getHref}
                        getCardHref={getCardHref}
                        gridSize={gridSize}
                        hasColumnReordering={hasColumnReordering}
                        headerIcon={hasHeader ? null : headerIcon}
                        height={height}
                        hovered={hovered}
                        highlighted={highlighted}
                        isDashboard={!!isDashboard}
                        isDocument={!!isDocument}
                        isEditing={!!isEditing}
                        isEmbeddingSdk={isEmbeddingSdk}
                        isFullscreen={!!isFullscreen}
                        isMetricsViewer={!!isMetricsViewer}
                        isMobile={!!isMobile}
                        isVisualizer={!!isVisualizer}
                        isVisualizerCard={isVisualizerDashCard}
                        isObjectDetail={isObjectDetail}
                        isPreviewing={isPreviewing}
                        isRawTable={isRawTable}
                        isQueryBuilder={!!isQueryBuilder}
                        isStandaloneQuestion={!!isStandaloneQuestion}
                        isSettings={!!isSettings}
                        isShowingDetailsOnlyColumns={
                          isShowingDetailsOnlyColumns
                        }
                        scrollToLastColumn={scrollToLastColumn}
                        mode={mode}
                        queryBuilderMode={queryBuilderMode}
                        // Unjustified type cast. FIXME
                        rawSeries={rawSeries as RawSeries}
                        visualizerRawSeries={visualizerRawSeries}
                        renderEmptyMessage={renderEmptyMessage}
                        renderTableHeader={renderTableHeader}
                        scrollToColumn={scrollToColumn}
                        selectedTimelineEventIds={selectedTimelineEventIds}
                        series={series}
                        settings={settings}
                        showAllLegendItems={showAllLegendItems}
                        hideLegend={hideLegend}
                        showTitle={!!showTitle}
                        tableHeaderHeight={tableHeaderHeight}
                        timelineEvents={timelineEvents}
                        timelineEventsVisibility={timelineEventsVisibility}
                        onTimelineEventsShown={onTimelineEventsShown}
                        onTimelineEventsEnabledChange={
                          onTimelineEventsEnabledChange
                        }
                        totalNumGridCols={totalNumGridCols}
                        visualizationIsClickable={this.visualizationIsClickable}
                        width={width}
                        zoomedRowIndex={zoomedRowIndex}
                        onZoomRow={onZoomRow}
                        onActionDismissal={this.hideActions}
                        onChangeCardAndRun={
                          this.props.onChangeCardAndRun
                            ? this.handleOnChangeCardAndRun
                            : null
                        }
                        onBrush={this.props.onBrush}
                        onDeselectTimelineEvents={onDeselectTimelineEvents}
                        onHoverChange={this.handleHoverChange}
                        onOpenChartSettings={onOpenChartSettings}
                        onOpenTimelines={onOpenTimelines}
                        onRender={this.onRender}
                        onRenderError={this.onRenderError}
                        onSelectTimelineEvents={onSelectTimelineEvents}
                        onSeeAllEvents={onSeeAllEvents}
                        onTogglePreviewing={onTogglePreviewing}
                        onUpdateVisualizationSettings={
                          onUpdateVisualizationSettings
                        }
                        onUpdateWarnings={onUpdateWarnings}
                        onUpdateGoalWarning={onUpdateGoalWarning}
                        onVisualizationClick={this.handleVisualizationClick}
                        onHeaderColumnReorder={this.props.onHeaderColumnReorder}
                        titleMenuItems={hasHeader ? undefined : titleMenuItems}
                        tableFooterExtraButtons={tableFooterExtraButtons}
                        // These props are only used by the table on the Erroring Questions admin page
                        isSelectable={isSelectable}
                        rowChecked={rowChecked}
                        onAllSelectClick={onAllSelectClick}
                        onRowSelectClick={onRowSelectClick}
                        isSortable={isSortable}
                        sorting={sorting}
                        onSortingChange={onSortingChange}
                      />
                    </VisualizationRenderedWrapper>
                  </Suspense>
                  {hasDevWatermark && <Watermark card={series[0].card} />}
                </div>
              )
            )}
          </DashCardCrossfade>
          <ChartTooltip hovered={hovered} settings={settings} />
          {this.props.onChangeCardAndRun && (
            <ConnectedClickActionsPopover
              clicked={clicked}
              clickActions={regularClickActions}
              onChangeCardAndRun={this.handleOnChangeCardAndRun}
              onUpdateQuestion={this.props.onUpdateQuestion}
              onSameOriginNavigation={this.props.onSameOriginNavigation}
              onClose={this.hideActions}
              series={series}
              onUpdateVisualizationSettings={onUpdateVisualizationSettings}
            />
          )}
        </Stack>
      </ErrorBoundary>
    );
  }
}

// eslint-disable-next-line import/no-default-export
export default _.compose(
  connect(mapStateToProps),
  ExplicitSize<VisualizationProps>({
    selector: ".CardVisualization",
    refreshMode: (props) => (props.isVisible ? "throttle" : "debounceLeading"),
  }),
)(
  forwardRef<HTMLDivElement, VisualizationProps>(
    function VisualizationForwardRef(props, ref) {
      const display = props.rawSeries?.[0]?.card?.display;
      const { loading: customVizLoading } =
        PLUGIN_CUSTOM_VIZ.useAutoLoadCustomVizPlugin(display);

      if (customVizLoading) {
        if (props.customVizLoadingView) {
          return <>{props.customVizLoadingView}</>;
        }

        if (props.isDashboard) {
          return (
            <DashCardLoadingView
              display="table"
              expectedDuration={props.expectedDuration}
              isSlow={props.isSlow}
            />
          );
        }

        return <VisualizationRunningState className={cx(CS.spread, CS.z2)} />;
      }

      return <Visualization {...props} forwardedRef={ref} />;
    },
  ),
) as ComponentType<VisualizationOwnProps>;
