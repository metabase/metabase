import type { LegendTitle } from "../types";

export function keyLegendTitles(titles: LegendTitle[]) {
  const occurrences = new Map<string, number>();
  return titles.map((title) => {
    const label = typeof title === "string" ? title : title[0];
    const occurrence = occurrences.get(label) ?? 0;
    occurrences.set(label, occurrence + 1);
    return { title, key: JSON.stringify([label, occurrence]) };
  });
}
