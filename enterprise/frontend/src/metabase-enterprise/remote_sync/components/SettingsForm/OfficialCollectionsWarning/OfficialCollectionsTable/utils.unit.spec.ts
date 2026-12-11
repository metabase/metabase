import { createMockCollection } from "metabase-types/api/mocks";

import { getRows } from "./utils";

const ROOT_COLLECTION = createMockCollection({
  id: "root",
  name: "Our analytics",
});
const MARKETING_COLLECTION = createMockCollection({
  id: 1,
  name: "Marketing",
  authority_level: null,
});

describe("getRows", () => {
  it("should nest official collections under their ancestors without root collection", () => {
    const sales = createMockCollection({
      id: 2,
      name: "Sales",
      authority_level: "official",
      effective_ancestors: [ROOT_COLLECTION, MARKETING_COLLECTION],
    });

    expect(getRows([sales])).toEqual([
      {
        id: 1,
        name: "Marketing",
        isOfficial: false,
        children: [{ id: 2, name: "Sales", isOfficial: true, children: [] }],
      },
    ]);
  });

  it("should merge shared ancestors into one row", () => {
    const sales = createMockCollection({
      id: 2,
      name: "Sales",
      authority_level: "official",
      effective_ancestors: [ROOT_COLLECTION, MARKETING_COLLECTION],
    });
    const campaigns = createMockCollection({
      id: 3,
      name: "Campaigns",
      authority_level: "official",
      effective_ancestors: [ROOT_COLLECTION, MARKETING_COLLECTION],
    });

    expect(getRows([sales, campaigns])).toEqual([
      {
        id: 1,
        name: "Marketing",
        isOfficial: false,
        children: [
          { id: 2, name: "Sales", isOfficial: true, children: [] },
          { id: 3, name: "Campaigns", isOfficial: true, children: [] },
        ],
      },
    ]);
  });

  it("should mark official ancestors as official without repeating them", () => {
    const reports = createMockCollection({
      id: 4,
      name: "Reports",
      authority_level: "official",
      effective_ancestors: [ROOT_COLLECTION],
    });
    const quarterly = createMockCollection({
      id: 5,
      name: "Quarterly",
      authority_level: "official",
      effective_ancestors: [
        ROOT_COLLECTION,
        createMockCollection({ id: 4, name: "Reports", authority_level: null }),
      ],
    });

    expect(getRows([quarterly, reports])).toEqual([
      {
        id: 4,
        name: "Reports",
        isOfficial: true,
        children: [
          { id: 5, name: "Quarterly", isOfficial: true, children: [] },
        ],
      },
    ]);
  });
});
