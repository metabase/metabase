import {
  createMockCard,
  createMockDashboard,
  createMockDashboardCard,
} from "metabase-types/api/mocks";

import { getSupportedCardsForSubscriptions } from "./get-supported-cards-for-subscriptions";

describe("getSupportedCardsForSubscriptions", () => {
  it("should return an empty array if dashboard is undefined", () => {
    const result = getSupportedCardsForSubscriptions(undefined);
    expect(result).toEqual([]);
  });

  it("should filter out virtual card display types", () => {
    const dashboard = createMockDashboard({
      dashcards: [
        createMockDashboardCard({ card: createMockCard({ display: "table" }) }),
        createMockDashboardCard({ card: createMockCard({ display: "pivot" }) }),
        createMockDashboardCard({ card: createMockCard({ display: "bar" }) }),
        createMockDashboardCard({
          card: createMockCard({ display: "iframe" }),
        }),
        createMockDashboardCard({ card: createMockCard({ display: "text" }) }),
        createMockDashboardCard({
          card: createMockCard({ display: "heading" }),
        }),
        createMockDashboardCard({
          card: createMockCard({ display: "action" }),
        }),
        createMockDashboardCard({ card: createMockCard({ display: "link" }) }),
      ],
    });

    const result = getSupportedCardsForSubscriptions(dashboard);

    expect(result).toHaveLength(3);
    expect(result).toEqual(
      expect.arrayContaining([
        expect.objectContaining({ display: "table" }),
        expect.objectContaining({ display: "pivot" }),
        expect.objectContaining({ display: "bar" }),
      ]),
    );
  });

  it("should use dashboard card titles as names of renamed cards", () => {
    const card = createMockCard({ name: "Orders" });
    const dashboard = createMockDashboard({
      dashcards: [
        createMockDashboardCard({
          id: 1,
          card,
          visualization_settings: { "card.title": "Orders - East" },
        }),
        createMockDashboardCard({
          id: 2,
          card,
          visualization_settings: { "card.title": "Orders - West" },
        }),
        createMockDashboardCard({ id: 3, card }),
        createMockDashboardCard({
          id: 4,
          card,
          visualization_settings: { "card.title": "" },
        }),
      ],
    });

    const result = getSupportedCardsForSubscriptions(dashboard);

    expect(result.map(({ name }) => name)).toEqual([
      "Orders - East",
      "Orders - West",
      "Orders",
      "Orders",
    ]);
  });
});
