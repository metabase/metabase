import { Icon } from "metabase/ui";
import type { IconName } from "metabase-types/api";

/**
 * PROTOTYPE: the app's icon for each name that the prototype uses. The app has no smaller
 * drawings, so a small icon is the app's one at a smaller size; and no up and down arrows, so a
 * select has the app's down arrow.
 */
const APP_ICONS = {
  aggregation: "sum",
  aggregation_small: "sum",
  calendar: "calendar",
  calendar_small: "calendar",
  category: "label",
  category_small: "label",
  chevronright_small: "chevronright",
  expand_small: "chevrondown",
  measure_small: "ruler",
  metric_small: "metric",
  number: "int",
  number_small: "int",
  pin: "location",
  pin_small: "location",
  search_small: "search",
  segment_small: "segment",
  settings_small: "gear",
  sliders_small: "sliders",
  warning_small: "warning",
  area: "area",
  bar: "bar",
  boxplot: "boxplot",
  bubble: "bubble",
  button: "click",
  copy: "clone",
  detail: "document",
  filter: "filter",
  folder: "folder",
  funnel_outline: "funnel",
  gauge: "gauge",
  horizontal_bar: "horizontal_bar",
  line: "line",
  lineandbar: "lineandbar",
  link: "link",
  map_viz: "pinmap",
  measure: "ruler",
  metric: "metric",
  new_card: "add_card",
  pie: "pie",
  pivot_table: "pivot_table",
  progress: "progress",
  replace: "refresh",
  sankey: "sankey",
  section: "section",
  smartscalar: "smartscalar",
  table: "table2",
  text: "string",
  trash: "trash",
  two_lines: "lines",
  waterfall: "waterfall",
  paintbrush: "palette",
  pen: "pencil",
} satisfies Record<string, IconName>;

export type PrototypeIconName = keyof typeof APP_ICONS;

// The app's icons that the prototype names differently
const ALIASES: Record<string, PrototypeIconName> = {
  funnel: "funnel_outline",
  pinmap: "map_viz",
  string: "text",
  table2: "table",
};

const isPrototypeIconName = (name: string): name is PrototypeIconName =>
  Object.hasOwn(APP_ICONS, name);

/** The prototype's name for the app's icon `name`, if it has one. */
export function getPrototypeIconName(name: string): PrototypeIconName | null {
  // "number" here is the icon of a number column, not of the app's number chart
  if (isPrototypeIconName(name) && name !== "number") {
    return name;
  }
  return ALIASES[name] ?? null;
}

/** PROTOTYPE: the app's icon for `name`. It takes the color of the text around it. */
export function PrototypeIcon({
  name,
  size = 16,
  className,
}: {
  name: PrototypeIconName;
  size?: number;
  className?: string;
}) {
  return (
    <Icon
      className={className}
      name={APP_ICONS[name]}
      size={size}
      aria-hidden
    />
  );
}
