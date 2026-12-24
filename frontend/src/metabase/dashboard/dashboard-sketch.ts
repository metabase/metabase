import * as Yup from "yup";

import { toSkeletonFiller } from "metabase/common/components/Skeletons/utils";
import {
  isDashcardInlineParameter,
  isHeadingDashCard,
  isTextDashCard,
} from "metabase/dashboard/utils";
import type { SkeletonMemoryStore } from "metabase/utils/skeleton-memory";
import type {
  Dashboard,
  DashboardCard,
  DashboardTab,
  DashboardTabId,
} from "metabase-types/api";

export type DashboardSketchCard = {
  tabId: DashboardTabId | null;
  col: number;
  row: number;
  size_x: number;
  size_y: number;
  kind: "chart" | "heading" | "text";
  /** A chart card's visualization type. */
  display?: string;
  /** Filler for a chart card's title, or for each line of a text card. */
  lines: string[];
};

/**
 * A dashboard's layout, without any of its content: every title, name and
 * line of text is filler of the same length. It's what the dashboard's loading
 * skeleton is drawn from.
 */
export type DashboardSketch = {
  title: string;
  isFixedWidth: boolean;
  hasLastEditInfo: boolean;
  tabs: { id: DashboardTabId; name: string }[];
  /**
   * The filters in the dashboard's header, which excludes inline ones. Their
   * slugs are only known for a dashboard that has loaded in this session.
   */
  parameters: { id: string; name: string; slug?: string }[];
  cards: DashboardSketchCard[];
};

const MAX_TEXT_LINES = 12;
const MAX_TEXT_LINE_LENGTH = 40;

const dashboardSketchSchema = Yup.object({
  title: Yup.string().defined(),
  isFixedWidth: Yup.boolean().required(),
  hasLastEditInfo: Yup.boolean().required(),
  tabs: Yup.array()
    .of(
      Yup.object({
        id: Yup.number().required(),
        name: Yup.string().defined(),
      }),
    )
    .required(),
  parameters: Yup.array()
    .of(
      Yup.object({
        id: Yup.string().required(),
        name: Yup.string().defined(),
      }),
    )
    .required(),
  cards: Yup.array()
    .of(
      Yup.object({
        tabId: Yup.number().nullable().defined(),
        col: Yup.number().required(),
        row: Yup.number().required(),
        size_x: Yup.number().required(),
        size_y: Yup.number().required(),
        kind: Yup.mixed<DashboardSketchCard["kind"]>()
          .oneOf(["chart", "heading", "text"])
          .required(),
        display: Yup.string().optional(),
        lines: Yup.array().of(Yup.string().defined()).required(),
      }),
    )
    .required(),
});

/** Remembers each dashboard's sketch by dashboard id. */
export const DASHBOARD_SKETCH_MEMORY: SkeletonMemoryStore<DashboardSketch> = {
  name: "dashboards",
  maxEntries: 50,
  schema: dashboardSketchSchema,
};

/**
 * The sketch as it's kept between visits. A filter's slug is made from its
 * name, so unlike the rest of the sketch it is content, and is left out.
 */
export function toRememberedDashboardSketch(
  sketch: DashboardSketch,
): DashboardSketch {
  return {
    ...sketch,
    parameters: sketch.parameters.map(({ id, name }) => ({ id, name })),
  };
}

function getTextLines(text: string): string[] {
  return text
    .split("\n")
    .slice(0, MAX_TEXT_LINES)
    .map((line) =>
      toSkeletonFiller(line.trim().slice(0, MAX_TEXT_LINE_LENGTH)),
    );
}

function getChartTitle(dashcard: DashboardCard): string {
  const title: unknown =
    dashcard.visualization_settings?.["card.title"] ?? dashcard.card?.name;

  return typeof title === "string" ? title : "";
}

function getSketchCard(dashcard: DashboardCard): DashboardSketchCard {
  const placement = {
    tabId: dashcard.dashboard_tab_id ?? null,
    col: dashcard.col,
    row: dashcard.row,
    size_x: dashcard.size_x,
    size_y: dashcard.size_y,
  };

  if (isHeadingDashCard(dashcard) || isTextDashCard(dashcard)) {
    return {
      ...placement,
      kind: isHeadingDashCard(dashcard) ? "heading" : "text",
      lines: getTextLines(dashcard.visualization_settings.text ?? ""),
    };
  }

  const title = getChartTitle(dashcard);

  return {
    ...placement,
    kind: "chart",
    display: dashcard.card?.display,
    lines: title ? [toSkeletonFiller(title)] : [],
  };
}

type SketchSource = Pick<
  Dashboard,
  "name" | "width" | "last-edit-info" | "parameters"
> & {
  tabs?: Pick<DashboardTab, "id" | "name">[];
  dashcards: DashboardCard[];
};

export function buildDashboardSketch({
  name,
  width,
  parameters,
  tabs = [],
  dashcards,
  "last-edit-info": lastEditInfo,
}: SketchSource): DashboardSketch {
  const headerParameters = (parameters ?? []).filter(
    (parameter) => !isDashcardInlineParameter(parameter.id, dashcards),
  );

  return {
    title: toSkeletonFiller(name),
    // Fixed is the default width for dashboards
    isFixedWidth: (width ?? "fixed") === "fixed",
    hasLastEditInfo: lastEditInfo != null,
    tabs: tabs.map(({ id, name }) => ({ id, name: toSkeletonFiller(name) })),
    parameters: headerParameters.map(({ id, slug, name }) => ({
      id,
      slug,
      name: toSkeletonFiller(name),
    })),
    cards: dashcards.map(getSketchCard),
  };
}

/** The cards on a tab, or all of them for a dashboard without tabs. */
export function getSketchTabCards(
  sketch: DashboardSketch,
  tabId: DashboardTabId | null,
): DashboardSketchCard[] {
  return tabId == null
    ? sketch.cards
    : sketch.cards.filter((card) => card.tabId === tabId);
}
