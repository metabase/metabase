import type { OmniPickerQuestionItem } from "metabase/common/components/Pickers";
import type {
  DashboardSidebarName,
  DashboardState,
} from "metabase/redux/store";
import { isNotNull } from "metabase/utils/types";
import type { CardType } from "metabase-types/api";

import type { EmbedDisplayParams } from "./types";

// A Record, so a new card type fails type-check until it says whether a
// dashboard can hold it
const DASHBOARD_CARD_MODEL_BY_CARD_TYPE: Record<
  CardType,
  OmniPickerQuestionItem["model"] | null
> = {
  question: "card",
  model: "dataset",
  metric: "metric",
  "product-analysis": "product-analysis",
};

/** The models of the saved cards a user can add to a dashboard. */
export const DASHBOARD_CARD_MODELS: OmniPickerQuestionItem["model"][] =
  Object.values(DASHBOARD_CARD_MODEL_BY_CARD_TYPE).filter(isNotNull);

export const SIDEBAR_NAME: Record<DashboardSidebarName, DashboardSidebarName> =
  {
    addQuestion: "addQuestion",
    action: "action",
    clickBehavior: "clickBehavior",
    editParameter: "editParameter",
    sharing: "sharing",
    settings: "settings",
    info: "info",
    events: "events",
  };

export const INITIAL_DASHBOARD_STATE: DashboardState = {
  dashboardId: null,
  selectedTabId: null,
  editingDashboard: null,
  dashboards: {},
  dashcards: {},
  dashcardData: {},
  linkTargets: { questions: {}, dashboards: {} },
  parameterValues: {},
  draftParameterValues: {},
  loadingDashCards: {
    loadingIds: [],
    loadingStatus: "idle" as const,
    startTime: null,
    endTime: null,
  },
  loadingControls: {
    isLoading: false,
  },
  isAddParameterPopoverOpen: false,
  isNavigatingBackToDashboard: false,
  slowCards: {},
  sidebar: { props: {} },
  timelineEvents: {
    overrides: {},
    enabledByDashCard: {},
    selection: null,
    hasTrackedEventsShown: false,
  },
  missingActionParameters: null,
  autoApplyFilters: {
    toastId: null,
    toastDashboardId: null,
  },
  tabDeletions: {},
};

export const DASHBOARD_SLOW_TIMEOUT = 15 * 1000;

export const DEFAULT_DASHBOARD_DISPLAY_OPTIONS: EmbedDisplayParams = {
  background: true,
  bordered: false,
  titled: true,
  cardTitled: true,
  hideParameters: null,
  font: null,
  theme: "light",
  downloadsEnabled: { pdf: true, results: true },
  // TODO: (Kelvin 2025-11-17) this will be removed when I work on EMB-1025
  withSubscriptions: true,
  withFooter: true,
  clickActionMode: undefined,
};
