import type { RecentCollectionItem, RecentItem } from "metabase-types/api";

// Typical names and models, so the skeleton measured from them has realistic
// line lengths.
const SAMPLE_ROWS: Pick<RecentCollectionItem, "name" | "model">[] = [
  { name: "Revenue by product category", model: "card" },
  { name: "Sales performance overview", model: "dashboard" },
  { name: "Weekly active users", model: "metric" },
  { name: "Orders by region and month", model: "card" },
  { name: "Marketing campaign results", model: "dashboard" },
];

/**
 * Recent items for a skeleton to measure while the real ones load. Their ids
 * match nothing, so they're only fit for rendering.
 */
export const SAMPLE_RECENT_ITEMS: RecentItem[] = SAMPLE_ROWS.map(
  ({ name, model }, index) => ({
    id: -(index + 1),
    name,
    model,
    timestamp: "",
    can_write: false,
    parent_collection: { id: null, name: "" },
  }),
);
