import _ from "underscore";

import { cardApi, dashboardApi } from "metabase/api";
import { runRtkEndpoint } from "metabase/api/utils/run-rtk-endpoint";
import { createThunkAction } from "metabase/redux";
import { UPDATE_DASHBOARD_AND_CARDS } from "metabase/redux/dashboard";
import type { StoreDashboard, StoreDashcard } from "metabase/redux/store";
import type { Location } from "metabase/router";
import { isQuestionDashCard } from "metabase/utils/dashboard";
import type {
  Card,
  CardId,
  ClickBehavior,
  DashCardId,
  Dashboard,
  ParameterId,
  UpdateCardRequest,
} from "metabase-types/api";
import { clickBehaviorIsValid } from "metabase-types/guards";

import { trackDashboardSaved } from "../analytics";
import {
  hasUnsavedQuery,
  isAdhocCard,
} from "../components/CardQuerySidebar/adhoc-card";
import { forgetCardDrafts } from "../components/CardQuerySidebar/card-drafts";
import { getDashboardBeforeEditing } from "../selectors";
import { getDashcardClickBehavior, getInlineParameterTabMap } from "../utils";

import { setEditingDashboard } from "./core";
import { fetchDashboard, fetchDashboardCardData } from "./data-fetching";
import {
  hasDashboardChanged,
  haveDashboardCardsChanged,
  trackAddedIFrameDashcards,
} from "./utils";

function setClickBehavior<T extends StoreDashcard>(
  card: T,
  clickBehavior: ClickBehavior | null | undefined,
): T {
  if (clickBehavior == null) {
    if (!card.visualization_settings) {
      return card;
    }
    const { click_behavior: _removed, ...visualizationSettings } =
      card.visualization_settings;
    return { ...card, visualization_settings: visualizationSettings };
  }
  return {
    ...card,
    visualization_settings: {
      ...card.visualization_settings,
      click_behavior: clickBehavior,
    },
  };
}

function keepExistingParameterSources(
  clickBehavior: ClickBehavior,
  hasParameter: (parameterId: ParameterId) => boolean,
): ClickBehavior {
  if (
    !("parameterMapping" in clickBehavior) ||
    !clickBehavior.parameterMapping
  ) {
    return clickBehavior;
  }
  return {
    ...clickBehavior,
    parameterMapping: Object.fromEntries(
      Object.entries(clickBehavior.parameterMapping).filter(
        ([, mapping]) =>
          mapping?.source?.type !== "parameter" ||
          hasParameter(mapping.source.id),
      ),
    ),
  };
}

function keepExistingClickBehaviorSources<T extends StoreDashcard>(
  dashcard: T,
  hasParameter: (parameterId: ParameterId) => boolean,
): T {
  const clickBehavior = getDashcardClickBehavior(dashcard);
  const columnSettings = dashcard.visualization_settings?.column_settings;
  if (!clickBehavior && !columnSettings) {
    return dashcard;
  }
  return {
    ...dashcard,
    visualization_settings: {
      ...dashcard.visualization_settings,
      ...(clickBehavior && {
        click_behavior: keepExistingParameterSources(
          clickBehavior,
          hasParameter,
        ),
      }),
      ...(columnSettings && {
        column_settings: _.mapObject(columnSettings, (settings) =>
          settings?.click_behavior
            ? {
                ...settings,
                click_behavior: keepExistingParameterSources(
                  settings.click_behavior,
                  hasParameter,
                ),
              }
            : settings,
        ),
      }),
    },
  };
}

export const UPDATE_DASHBOARD = "metabase/dashboard/UPDATE_DASHBOARD";

export const updateDashboardAndCards = createThunkAction(
  UPDATE_DASHBOARD_AND_CARDS,
  function (location?: Omit<Location, "query" | "action">) {
    return async function (dispatch, getState) {
      const startTime = performance.now();
      const state = getState();
      const { dashboards, dashcards, dashboardId } = state.dashboard;

      if (dashboardId == null) {
        return;
      }

      const storeDashboard = dashboards[dashboardId];
      if (!storeDashboard) {
        return;
      }

      const dashboard: Omit<StoreDashboard, "dashcards"> & {
        dashcards: StoreDashcard[];
      } = {
        ...storeDashboard,
        dashcards: storeDashboard.dashcards
          .map((dashcardId: DashCardId) => dashcards[dashcardId])
          .filter((dashcard): dashcard is StoreDashcard => dashcard != null),
      };

      const dashboardBeforeEditing = getDashboardBeforeEditing(state);

      if (dashboardBeforeEditing) {
        const dashboardHasChanged = hasDashboardChanged(
          dashboard,
          dashboardBeforeEditing,
        );

        const cardsHaveChanged = haveDashboardCardsChanged(
          dashboard.dashcards,
          dashboardBeforeEditing.dashcards,
        );

        if (!cardsHaveChanged && !dashboardHasChanged) {
          dispatch(setEditingDashboard(null, location));
          return;
        }
      }

      // clean invalid dashcards
      // We currently only do this for dashcard click behavior.
      // Invalid (partially complete) states are fine during editing,
      // but we should restore the previous value if saved while invalid.
      dashboard.dashcards = dashboard.dashcards.map((card, index) => {
        if (!clickBehaviorIsValid(getDashcardClickBehavior(card))) {
          const startingValue =
            dashboardBeforeEditing?.dashcards?.[index] &&
            getDashcardClickBehavior(dashboardBeforeEditing.dashcards[index]);
          return setClickBehavior(card, startingValue);
        }
        return card;
      });

      // update parameter mappings
      const inlineParameterTabMap = getInlineParameterTabMap(dashboard);
      const inlineParameterIds: ParameterId[] = Object.keys(
        inlineParameterTabMap,
      );

      dashboard.dashcards = dashboard.dashcards.map((dc) => {
        const hasParameter = (parameterId: ParameterId) =>
          (dashboard.parameters ?? []).some(
            (parameter) => parameter.id === parameterId,
          );
        const shouldKeepInlineMapping = (parameterId: ParameterId) => {
          const isInlineParameter = inlineParameterIds.includes(parameterId);
          const isOwnInlineParameter =
            "inline_parameters" in dc
              ? (dc.inline_parameters ?? []).includes(parameterId)
              : false;

          if (
            isInlineParameter &&
            !isOwnInlineParameter &&
            (dashboard.tabs ?? []).length > 1
          ) {
            const parameterTabId = inlineParameterTabMap[parameterId];
            return parameterTabId === dc.dashboard_tab_id;
          }
          return true;
        };

        const parameter_mappings = (dc.parameter_mappings ?? []).filter(
          (mapping) => {
            if (!hasParameter(mapping.parameter_id)) {
              return false;
            }
            if (!shouldKeepInlineMapping(mapping.parameter_id)) {
              return false;
            }

            // filter out mappings for deleted series
            if ("action_id" in dc || !dc.card_id || !("card_id" in mapping)) {
              return true;
            }

            const mappedCardId =
              typeof mapping.card_id === "number" ? mapping.card_id : null;
            if (mappedCardId == null) {
              return false;
            }

            return (
              dc.card_id === mappedCardId ||
              _.findWhere(dc.series ?? [], { id: mappedCardId })
            );
          },
        );
        return keepExistingClickBehaviorSources(
          Object.assign({}, dc, { parameter_mappings }),
          hasParameter,
        );
      });

      // PROTOTYPE: questions built on the dashboard, one per series of a card, become dashboard
      // questions: the dashboard owns them, and they don't show in collections
      const saveBuiltCard = async (card: Card): Promise<Card> => {
        const { id, name, dataset_query, display, visualization_settings } =
          card;
        if (
          !hasUnsavedQuery(card) ||
          dataset_query == null ||
          !("database" in dataset_query)
        ) {
          return card;
        }
        if (!isAdhocCard(card)) {
          // a question built here earlier and edited since: it follows the card
          return dispatch(
            cardApi.endpoints.updateCard.initiate({
              id,
              name,
              dataset_query,
              display,
              visualization_settings,
            }),
          ).unwrap();
        }
        return dispatch(
          cardApi.endpoints.createCard.initiate({
            name,
            dataset_query,
            display,
            visualization_settings,
            type: "question",
            collection_id: dashboard.collection_id,
            dashboard_id: dashboard.id,
          }),
        ).unwrap();
      };
      dashboard.dashcards = await Promise.all(
        dashboard.dashcards.map(async (dc): Promise<StoreDashcard> => {
          if (dc.isRemoved || !isQuestionDashCard(dc)) {
            return dc;
          }
          const card = await saveBuiltCard(dc.card);
          const series = await Promise.all(
            (dc.series ?? []).map(saveBuiltCard),
          );
          // the filter mappings of a built series follow it to its saved card
          const savedIds = new Map<CardId, CardId>([
            [dc.card.id, card.id],
            ...(dc.series ?? []).map((seriesCard, index): [CardId, CardId] => [
              seriesCard.id,
              series[index].id,
            ]),
          ]);
          const parameter_mappings = (dc.parameter_mappings ?? []).map(
            (mapping) =>
              "card_id" in mapping && typeof mapping.card_id === "number"
                ? {
                    ...mapping,
                    card_id: savedIds.get(mapping.card_id) ?? mapping.card_id,
                  }
                : mapping,
          );
          return { ...dc, card, card_id: card.id, series, parameter_mappings };
        }),
      );
      // the saved questions have new ids: the series are read back from them from now on
      forgetCardDrafts();

      // update modified cards
      await Promise.all(
        dashboard.dashcards
          .filter((dc) => "isDirty" in dc.card && Boolean(dc.card.isDirty))
          .map((dc) =>
            dispatch(
              cardApi.endpoints.updateCard.initiate(
                // Unjustified type cast. FIXME
                dc.card as UpdateCardRequest,
              ),
            ).unwrap(),
          ),
      );

      trackAddedIFrameDashcards(dashboard);

      const dashcardsToUpdate = dashboard.dashcards
        .filter((dc) => !dc.isRemoved)
        .map((dc) => {
          const baseDashcard = {
            id: dc.id,
            card_id: dc.card_id,
            dashboard_tab_id: dc.dashboard_tab_id,
            row: dc.row,
            col: dc.col,
            size_x: dc.size_x,
            size_y: dc.size_y,
            visualization_settings: dc.visualization_settings,
            parameter_mappings: dc.parameter_mappings,
          };

          return {
            ...baseDashcard,
            ...("action_id" in dc ? { action_id: dc.action_id } : null),
            ...("series" in dc ? { series: dc.series } : null),
            ...("inline_parameters" in dc
              ? { inline_parameters: dc.inline_parameters }
              : null),
          };
        });

      const tabsToUpdate = (dashboard.tabs ?? [])
        .filter((tab) => !tab.isRemoved)
        .map(({ id, name }) => ({ id, name }));

      // PROTOTYPE: the caching policy has its own endpoint, which the "Save" button calls
      const { prototypeCacheStrategy: _policy, ...dashboardToSave } = dashboard;

      // `runRtkEndpoint` is untyped; `updateDashboard` responds with the saved dashboard
      const updatedDashboard = (await runRtkEndpoint(
        {
          ...dashboardToSave,
          dashcards: dashcardsToUpdate,
          tabs: tabsToUpdate,
        },
        dispatch,
        dashboardApi.endpoints.updateDashboard,
      )) as Dashboard;

      const endTime = performance.now();
      const duration_milliseconds = Math.trunc(endTime - startTime);
      if (typeof dashboard.id === "number") {
        trackDashboardSaved({
          dashboard_id: dashboard.id,
          duration_milliseconds,
        });
      }

      dispatch(setEditingDashboard(null, location));

      // Reset the dashboard state from the save response instead of re-fetching
      // it. Re-using the just-returned dashboard avoids an extra round-trip and
      // the race condition where a parameter-less GET could cancel the
      // parameterized card-data fetch below on slow networks.
      await dispatch(
        fetchDashboard({
          dashId: dashboard.id,
          queryParams: {},
          options: {
            preserveParameters: false,
            prefetchedDashboard: updatedDashboard,
          },
        }),
      );

      // There might have been changes to dashboard card-filter wiring,
      // which require re-fetching card data (issue #35503). We expect
      // the fetchDashboardCardData to decide which cards to fetch.
      dispatch(
        fetchDashboardCardData({
          reload: false,
          clearCache: false,
        }),
      );
    };
  },
);

export const updateDashboard = createThunkAction(
  UPDATE_DASHBOARD,
  function ({ attributeNames }: { attributeNames: string[] }) {
    return async function (dispatch, getState) {
      const state = getState();
      const { dashboards, dashboardId } = state.dashboard;

      if (dashboardId == null) {
        return;
      }

      const dashboard = dashboards[dashboardId];

      if (!dashboard) {
        console.warn(`no dashboard with id ${dashboardId} were found`);
        return;
      }

      if (attributeNames.length > 0) {
        const attributes = _.pick(dashboard, attributeNames);

        await runRtkEndpoint(
          { id: dashboardId, ...attributes },
          dispatch,
          dashboardApi.endpoints.updateDashboard,
        );
      }

      // make sure that we've fully cleared out any dirty state from editing (this is overkill, but simple)
      dispatch(
        fetchDashboard({
          dashId: dashboard.id,
          queryParams: {},
          options: { preserveParameters: true },
        }),
      );
    };
  },
);
