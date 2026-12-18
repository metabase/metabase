import aggregationSmallIcon from "metabase/prototype_img/icons/Icon=aggregation-small.svg?source";
import aggregationIcon from "metabase/prototype_img/icons/Icon=aggregation.svg?source";
import areaIcon from "metabase/prototype_img/icons/Icon=area.svg?source";
import barIcon from "metabase/prototype_img/icons/Icon=bar.svg?source";
import boxplotIcon from "metabase/prototype_img/icons/Icon=boxplot.svg?source";
import bubbleIcon from "metabase/prototype_img/icons/Icon=bubble.svg?source";
import buttonIcon from "metabase/prototype_img/icons/Icon=button.svg?source";
import calendarSmallIcon from "metabase/prototype_img/icons/Icon=calendar-small.svg?source";
import calendarIcon from "metabase/prototype_img/icons/Icon=calendar.svg?source";
import categorySmallIcon from "metabase/prototype_img/icons/Icon=category-small.svg?source";
import categoryIcon from "metabase/prototype_img/icons/Icon=category.svg?source";
import chevronrightSmallIcon from "metabase/prototype_img/icons/Icon=chevronright-small.svg?source";
import copyIcon from "metabase/prototype_img/icons/Icon=copy.svg?source";
import detailIcon from "metabase/prototype_img/icons/Icon=detail.svg?source";
import expandSmallIcon from "metabase/prototype_img/icons/Icon=expand-small.svg?source";
import filterIcon from "metabase/prototype_img/icons/Icon=filter.svg?source";
import folderIcon from "metabase/prototype_img/icons/Icon=folder.svg?source";
import funnelOutlineIcon from "metabase/prototype_img/icons/Icon=funnel_outline.svg?source";
import gaugeIcon from "metabase/prototype_img/icons/Icon=gauge.svg?source";
import horizontalBarIcon from "metabase/prototype_img/icons/Icon=horizontal_bar.svg?source";
import lineIcon from "metabase/prototype_img/icons/Icon=line.svg?source";
import lineandbarIcon from "metabase/prototype_img/icons/Icon=lineandbar.svg?source";
import linkIcon from "metabase/prototype_img/icons/Icon=link.svg?source";
import mapVizIcon from "metabase/prototype_img/icons/Icon=map_viz.svg?source";
import measureSmallIcon from "metabase/prototype_img/icons/Icon=measure-small.svg?source";
import measureIcon from "metabase/prototype_img/icons/Icon=measure.svg?source";
import metricSmallIcon from "metabase/prototype_img/icons/Icon=metric-small.svg?source";
import metricIcon from "metabase/prototype_img/icons/Icon=metric.svg?source";
import newCardIcon from "metabase/prototype_img/icons/Icon=new_card.svg?source";
import numberSmallIcon from "metabase/prototype_img/icons/Icon=number-small.svg?source";
import numberIcon from "metabase/prototype_img/icons/Icon=number.svg?source";
import pieIcon from "metabase/prototype_img/icons/Icon=pie.svg?source";
import pinSmallIcon from "metabase/prototype_img/icons/Icon=pin-small.svg?source";
import pinIcon from "metabase/prototype_img/icons/Icon=pin.svg?source";
import pivotTableIcon from "metabase/prototype_img/icons/Icon=pivot_table.svg?source";
import progressIcon from "metabase/prototype_img/icons/Icon=progress.svg?source";
import replaceIcon from "metabase/prototype_img/icons/Icon=replace.svg?source";
import sankeyIcon from "metabase/prototype_img/icons/Icon=sankey.svg?source";
import searchSmallIcon from "metabase/prototype_img/icons/Icon=search-small.svg?source";
import sectionIcon from "metabase/prototype_img/icons/Icon=section.svg?source";
import segmentSmallIcon from "metabase/prototype_img/icons/Icon=segment-small.svg?source";
import settingsSmallIcon from "metabase/prototype_img/icons/Icon=settings-small.svg?source";
import slidersSmallIcon from "metabase/prototype_img/icons/Icon=sliders-small.svg?source";
import smartscalarIcon from "metabase/prototype_img/icons/Icon=smartscalar.svg?source";
import tableIcon from "metabase/prototype_img/icons/Icon=table.svg?source";
import textIcon from "metabase/prototype_img/icons/Icon=text.svg?source";
import trashIcon from "metabase/prototype_img/icons/Icon=trash.svg?source";
import twoLinesIcon from "metabase/prototype_img/icons/Icon=two_lines.svg?source";
import warningSmallIcon from "metabase/prototype_img/icons/Icon=warning-small.svg?source";
import waterfallIcon from "metabase/prototype_img/icons/Icon=waterfall.svg?source";
import paintbrushIcon from "metabase/prototype_img/icons/lucide-paintbrush-vertical.svg?source";
import penIcon from "metabase/prototype_img/icons/lucide-pen.svg?source";
import { Icon } from "metabase/ui";
import type { IconName } from "metabase-types/api";

import { PROTOTYPE_VERSION, isVersionCOrLater } from "../settings";
import { usePrototypeSetting } from "../use-prototype-setting";

const ICONS = {
  aggregation: aggregationIcon,
  aggregation_small: aggregationSmallIcon,
  calendar: calendarIcon,
  calendar_small: calendarSmallIcon,
  category: categoryIcon,
  category_small: categorySmallIcon,
  chevronright_small: chevronrightSmallIcon,
  expand_small: expandSmallIcon,
  measure_small: measureSmallIcon,
  metric_small: metricSmallIcon,
  number: numberIcon,
  number_small: numberSmallIcon,
  pin: pinIcon,
  pin_small: pinSmallIcon,
  search_small: searchSmallIcon,
  segment_small: segmentSmallIcon,
  settings_small: settingsSmallIcon,
  sliders_small: slidersSmallIcon,
  warning_small: warningSmallIcon,
  area: areaIcon,
  bar: barIcon,
  boxplot: boxplotIcon,
  bubble: bubbleIcon,
  button: buttonIcon,
  copy: copyIcon,
  detail: detailIcon,
  filter: filterIcon,
  folder: folderIcon,
  funnel_outline: funnelOutlineIcon,
  gauge: gaugeIcon,
  horizontal_bar: horizontalBarIcon,
  line: lineIcon,
  lineandbar: lineandbarIcon,
  link: linkIcon,
  map_viz: mapVizIcon,
  measure: measureIcon,
  metric: metricIcon,
  new_card: newCardIcon,
  pie: pieIcon,
  pivot_table: pivotTableIcon,
  progress: progressIcon,
  replace: replaceIcon,
  sankey: sankeyIcon,
  section: sectionIcon,
  smartscalar: smartscalarIcon,
  table: tableIcon,
  text: textIcon,
  trash: trashIcon,
  two_lines: twoLinesIcon,
  waterfall: waterfallIcon,
  paintbrush: paintbrushIcon,
  pen: penIcon,
};

export type PrototypeIconName = keyof typeof ICONS;

/**
 * PROTOTYPE (Version C): the app's icon that is shown in place of each new icon, as Version C
 * uses only the app's icons. The app has no smaller drawings, so a small icon is the app's one
 * at a smaller size; and no up and down arrows, so a select has the app's down arrow.
 */
const APP_ICONS: Record<PrototypeIconName, IconName> = {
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
};

/** PROTOTYPE: Version C shows the app's icons everywhere, and none of the new ones. */
export function useUsesAppIcons() {
  const [version] = usePrototypeSetting(PROTOTYPE_VERSION);
  return isVersionCOrLater(version);
}

// The app's icons that have another name among the new ones
const ALIASES: Record<string, PrototypeIconName> = {
  funnel: "funnel_outline",
  pinmap: "map_viz",
  string: "text",
  table2: "table",
};

const isPrototypeIconName = (name: string): name is PrototypeIconName =>
  Object.hasOwn(ICONS, name);

/** The new icon to try in place of the app's icon `name`, if there is one. */
export function getPrototypeIconName(name: string): PrototypeIconName | null {
  // "number" here is the icon of a number column, not of the app's number chart
  if (isPrototypeIconName(name) && name !== "number") {
    return name;
  }
  return ALIASES[name] ?? null;
}

// The files are inlined, not emitted: the dev server writes the license banner
// into an SVG file it emits after it started, and the image then fails to load.
const toDataUri = (svg: string) =>
  `data:image/svg+xml;utf8,${encodeURIComponent(svg)}`;

/**
 * PROTOTYPE: an icon that is being tried out, from the files in `metabase/prototype_img/icons`. The
 * files are drawn as they are, so the icon keeps its own color. In Version C it is the app's icon
 * for the same thing, which takes the color of the text around it.
 */
export function PrototypeIcon({
  name,
  size = 16,
  className,
}: {
  name: PrototypeIconName;
  size?: number;
  className?: string;
}) {
  const usesAppIcons = useUsesAppIcons();
  if (usesAppIcons) {
    return (
      <Icon
        className={className}
        name={APP_ICONS[name]}
        size={size}
        aria-hidden
      />
    );
  }
  return (
    <img
      className={className}
      src={toDataUri(ICONS[name])}
      width={size}
      height={size}
      alt=""
      aria-hidden
      draggable={false}
    />
  );
}
