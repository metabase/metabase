/* eslint-disable @typescript-eslint/no-unsafe-return -- FIXME: any-typed values */
import querystring from "querystring";

import { hasColumnLevelClickBehavior } from "metabase/dashboard/utils";
import type { ClickBehaviorExtraData } from "metabase/dashboard/utils/click-behavior";
import {
  formatSourceForTarget,
  getTargetForQueryParams,
} from "metabase/dashboard/utils/click-behavior";
import * as Urls from "metabase/urls";
import { checkNotNull } from "metabase/utils/types";
import type { ValueAndColumnForColumnNameDate } from "metabase/value-formatting";
import {
  getDataFromClicked,
  renderLinkURLForClick,
} from "metabase/value-formatting";
import type { ClickObject } from "metabase/visualizations/types";
import type { ComputedVisualizationSettings } from "metabase/viz-core";
import * as Lib from "metabase-lib";
import type Question from "metabase-lib/v1/Question";
import type { ParameterWithTarget } from "metabase-lib/v1/parameters/types";
import { isDate } from "metabase-lib/v1/types/utils/isa";
import type {
  ClickBehavior,
  ClickBehaviorParameterMapping,
  ClickBehaviorSource,
  DashboardCard,
  ParameterValueOrArray,
} from "metabase-types/api";
import { isVisualizerDashboardCard } from "metabase-types/guards/dashboard";

import { getStructuredQuestionUrlWithParameters } from "./question-url";
import type {
  ClickBehaviorClickObject,
  ClickBehaviorDataOptions,
  ClickBehaviorProperties,
  DashboardDrillType,
  DrillExtraData,
  ParameterIdValuePair,
} from "./types";

export function getDashboardDrillType(
  clicked: ClickObject,
): DashboardDrillType | null {
  const clickBehavior = getClickBehavior(clicked);
  if (clickBehavior == null) {
    return null;
  }

  const { type, linkType, targetId, tabId, extraData } = getClickBehaviorData(
    clicked,
    clickBehavior,
  );

  if (type === "link" && linkType === "dashboard" && targetId != null) {
    const dashboard = extraData?.dashboard;
    // Public dashboards use a UUID in state; their tabs retain the numeric dashboard ID.
    const isCurrentDashboard =
      dashboard?.id === targetId ||
      dashboard?.tabs?.some(
        (tab) => tab.id === tabId && tab.dashboard_id === targetId,
      );

    if (isCurrentDashboard) {
      return "dashboard-reset";
    }
  }

  if (!hasLinkTargetData(clickBehavior, extraData)) {
    return null;
  }

  if (type === "crossfilter") {
    return "dashboard-filter";
  } else if (type === "link") {
    if (linkType === "url") {
      return "link-url";
    } else if (linkType === "dashboard") {
      return "dashboard-url";
    } else if (linkType === "question" && extraData && extraData.questions) {
      return "question-url";
    }
  }

  return null;
}

export function getDashboardDrillTab(clicked: ClickObject) {
  const clickBehavior = checkNotNull(getClickBehavior(clicked));
  const { tabId } = getClickBehaviorData(clicked, clickBehavior);

  return tabId;
}

export function getDashboardDrillParameters(clicked: ClickObject) {
  const clickBehavior = checkNotNull(getClickBehavior(clicked));
  const { data, parameterMapping, extraData } = getClickBehaviorData(
    clicked,
    clickBehavior,
  );

  return getParameterIdValuePairs(parameterMapping, {
    data,
    extraData,
    clickBehavior,
  });
}

export function getDashboardDrillLinkUrl(clicked: ClickObject) {
  const clickBehavior = checkNotNull(getClickBehavior(clicked));
  const { data, linkTemplate } = getClickBehaviorData(clicked, clickBehavior);

  return renderLinkURLForClick(linkTemplate || "", data);
}

export function getDashboardDrillUrl(clicked: ClickObject) {
  const clickBehavior = checkNotNull(getClickBehavior(clicked));
  const { data, extraData, linkType, parameterMapping, tabId, targetId } =
    getClickBehaviorData(clicked, clickBehavior);

  const targetDashboardId = checkNotNull(
    linkType === "dashboard" ? targetId : undefined,
  );
  const targetDashboard = checkNotNull(
    extraData?.dashboards?.[targetDashboardId],
  );
  const targetDefaultParameters = Object.fromEntries(
    checkNotNull(targetDashboard.parameters).map((parameter) => [
      parameter.slug,
      parameter.default ?? "",
    ]),
  );

  const baseQueryParams = getParameterValuesBySlug(parameterMapping, {
    data,
    extraData,
    clickBehavior,
  });

  const tabParams = typeof tabId === "undefined" ? {} : { tab: tabId };

  const queryParams = {
    ...targetDefaultParameters,
    ...baseQueryParams,
    ...tabParams,
  };

  const path = Urls.dashboard({ id: targetDashboardId });
  return `${path}?${querystring.stringify(queryParams)}`;
}

export function getDashboardDrillQuestionUrl(
  question: Question,
  clicked: ClickObject,
) {
  const clickBehavior = checkNotNull(getClickBehavior(clicked));
  const { data, extraData, linkType, parameterMapping, targetId } =
    getClickBehaviorData(clicked, clickBehavior);

  const targetCardId = checkNotNull(
    linkType === "question" ? targetId : undefined,
  );
  const targetCard = checkNotNull(extraData?.questions?.[targetCardId]);
  const baseQuestion = question.setCard(targetCard).lockDisplay();
  const targetQuestion =
    // Pivot tables cannot work when there is an extra stage added on top of breakouts and aggregations
    baseQuestion.display() === "pivot"
      ? baseQuestion
      : baseQuestion.setQuery(Lib.ensureFilterStage(baseQuestion.query()));

  // The cast covers what `ParameterWithTarget` requires, but these entries
  // lack: `name` (never read by URL building) and a target on non-dimension mappings.
  const parameters = Object.values(parameterMapping ?? {}).map(
    ({ target, id, source }) => ({
      target: target.type === "dimension" ? target.dimension : undefined,
      id,
      slug: id,
      type: getTypeForSource(source, data, extraData),
    }),
  ) as ParameterWithTarget[];

  const queryParams = getParameterValuesBySlug(parameterMapping, {
    data,
    extraData,
    clickBehavior,
  });

  const isTargetQuestionNative = Lib.queryDisplayInfo(
    targetQuestion.query(),
  ).isNative;
  const originalQuestion = targetQuestion;

  return !isTargetQuestionNative
    ? getStructuredQuestionUrlWithParameters(
        targetQuestion,
        originalQuestion,
        parameters,
        queryParams,
      )
    : Urls.question(targetQuestion, { query: queryParams });
}

export function getClickBehavior(
  clicked: ClickBehaviorClickObject,
): ClickBehavior | undefined {
  const settings: ComputedVisualizationSettings = clicked?.settings || {};
  const dashcard = clicked?.extraData?.dashcard;
  const columnSettings = clicked?.column
    ? settings.column?.(clicked.column)
    : undefined;

  if (dashcard && isObjectDetailDashCard(dashcard)) {
    return hasStoredCardClickBehavior(dashcard)
      ? settings.click_behavior
      : columnSettings?.click_behavior;
  }

  if (dashcard) {
    return hasColumnLevelClickBehavior(dashcard)
      ? columnSettings?.click_behavior
      : settings.click_behavior;
  }

  // Standalone SDK questions can have column links without a dashboard card.
  return columnSettings?.click_behavior || settings.click_behavior;
}

function isObjectDetailDashCard(dashcard: DashboardCard) {
  return (
    !isVisualizerDashboardCard(dashcard) && dashcard.card.display === "object"
  );
}

function hasStoredCardClickBehavior({
  card,
  visualization_settings,
}: DashboardCard) {
  return (
    visualization_settings?.click_behavior != null ||
    card.visualization_settings?.click_behavior != null
  );
}

export function getClickBehaviorData(
  clicked: ClickBehaviorClickObject,
  clickBehavior: ClickBehaviorProperties,
) {
  // The spread (vs picking fields) preserves the linkType discrimination, so
  // callers can narrow targetId.
  return {
    ...clickBehavior,
    data: getDataFromClicked(clicked),
    extraData: clicked.extraData,
  };
}

export function getParameterIdValuePairs(
  parameterMapping: ClickBehaviorParameterMapping | undefined,
  { data, extraData, clickBehavior }: ClickBehaviorDataOptions,
): ParameterIdValuePair[] {
  return Object.values(parameterMapping ?? {}).map(({ source, target, id }) => {
    return [
      id,
      formatSourceForTarget(source, target, {
        data,
        extraData: extraData ?? {},
        clickBehavior,
      }),
    ];
  });
}

export function getParameterValuesBySlug(
  parameterMapping: ClickBehaviorParameterMapping | undefined,
  { data, extraData, clickBehavior }: ClickBehaviorDataOptions,
): Record<string, ParameterValueOrArray> {
  return Object.fromEntries(
    Object.values(parameterMapping ?? {})
      .map(({ source, target }) => [
        getTargetForQueryParams(target, {
          extraData: extraData ?? {},
          clickBehavior,
        }),
        formatSourceForTarget(source, target, {
          data,
          extraData: extraData ?? {},
          clickBehavior,
        }),
      ])
      .filter(([key, value]) => key != null && value != null),
  );
}

function getTypeForSource(
  source: ClickBehaviorSource,
  data: ValueAndColumnForColumnNameDate,
  extraData: ClickBehaviorExtraData | undefined,
): string {
  if (source.type === "parameter") {
    const parameters = extraData?.dashboard?.parameters ?? [];
    const parameter = parameters.find((p) => p.id === source.id);
    return parameter?.type ?? "text";
  }

  const datum = data[source.type][source.id.toLowerCase()] || [];
  if (datum.column && isDate(datum.column)) {
    return "date";
  }

  return "text";
}

function hasLinkTargetData(
  clickBehavior: ClickBehaviorProperties,
  extraData: DrillExtraData | undefined,
) {
  const { linkType, targetId } = clickBehavior;
  if (linkType === "question") {
    return targetId != null && extraData?.questions?.[targetId] != null;
  } else if (linkType === "dashboard") {
    return targetId != null && extraData?.dashboards?.[targetId] != null;
  }
  return true;
}
