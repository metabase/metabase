import type { Dashboard } from "metabase-types/api";
import {
  createMockCard,
  createMockDashboard,
  createMockDashboardCard,
  createMockDashboardTab,
  createMockHeadingDashboardCard,
  createMockParameter,
  createMockTextDashboardCard,
} from "metabase-types/api/mocks";

import {
  DASHBOARD_SKETCH_MEMORY,
  type DashboardSketch,
  buildDashboardSketch,
  getSketchTabCards,
  toRememberedDashboardSketch,
} from "./dashboard-sketch";

const OVERVIEW_TAB_ID = 100;
const DETAILS_TAB_ID = 200;

const createDashboard = (opts?: Partial<Dashboard>): Dashboard =>
  createMockDashboard({
    name: "Quarterly Revenue 2024",
    width: "full",
    tabs: [
      createMockDashboardTab({ id: OVERVIEW_TAB_ID, name: "Overview" }),
      createMockDashboardTab({ id: DETAILS_TAB_ID, name: "Deep dive" }),
    ],
    parameters: [
      createMockParameter({
        id: "state-filter",
        slug: "state",
        name: "Customer State",
      }),
      createMockParameter({
        id: "date-filter",
        slug: "date",
        name: "Created At",
      }),
    ],
    dashcards: [
      createMockHeadingDashboardCard({
        id: 1,
        dashboard_tab_id: OVERVIEW_TAB_ID,
        col: 0,
        row: 0,
        size_x: 24,
        size_y: 1,
        text: "North America",
      }),
      createMockDashboardCard({
        id: 2,
        dashboard_tab_id: OVERVIEW_TAB_ID,
        col: 0,
        row: 1,
        size_x: 12,
        size_y: 6,
        card: createMockCard({ name: "Orders by Month", display: "line" }),
      }),
      createMockTextDashboardCard({
        id: 3,
        dashboard_tab_id: DETAILS_TAB_ID,
        col: 12,
        row: 1,
        size_x: 6,
        size_y: 3,
        text: "Read me first\n\n  Sales are up 12%  ",
      }),
    ],
    ...opts,
  });

/** What a sketch reads back as once it has been through storage. */
const roundTrip = (sketch: DashboardSketch): unknown =>
  JSON.parse(JSON.stringify(sketch));

const validate = (value: unknown) =>
  DASHBOARD_SKETCH_MEMORY.schema.validateSync(value, { strict: true });

describe("buildDashboardSketch", () => {
  it("replaces the dashboard's name with filler of the same length", () => {
    const sketch = buildDashboardSketch(createDashboard());

    expect(sketch.title).toBe("Xxxxxxxxx Xxxxxxx 0000");
  });

  it("keeps each tab's id and replaces its name with filler", () => {
    const sketch = buildDashboardSketch(createDashboard());

    expect(sketch.tabs).toEqual([
      { id: OVERVIEW_TAB_ID, name: "Xxxxxxxx" },
      { id: DETAILS_TAB_ID, name: "Xxxx xxxx" },
    ]);
  });

  it("has no tabs for a dashboard without them", () => {
    const sketch = buildDashboardSketch(createDashboard({ tabs: undefined }));

    expect(sketch.tabs).toEqual([]);
  });

  it("keeps each filter's id and slug and replaces its name with filler", () => {
    const sketch = buildDashboardSketch(createDashboard());

    expect(sketch.parameters).toEqual([
      { id: "state-filter", slug: "state", name: "Xxxxxxxx Xxxxx" },
      { id: "date-filter", slug: "date", name: "Xxxxxxx Xx" },
    ]);
  });

  it("leaves filter slugs, which are made from the filters' names, out of what's remembered", () => {
    const sketch = buildDashboardSketch(createDashboard());
    const remembered = toRememberedDashboardSketch(sketch);

    expect(remembered).toEqual({
      ...sketch,
      parameters: [
        { id: "state-filter", name: "Xxxxxxxx Xxxxx" },
        { id: "date-filter", name: "Xxxxxxx Xx" },
      ],
    });
    expect(
      DASHBOARD_SKETCH_MEMORY.schema.validateSync(remembered, { strict: true }),
    ).toEqual(remembered);
  });

  it("leaves out filters that sit inline on a card", () => {
    const sketch = buildDashboardSketch(
      createDashboard({
        dashcards: [
          createMockDashboardCard({
            id: 1,
            inline_parameters: ["date-filter"],
          }),
        ],
      }),
    );

    expect(sketch.parameters.map(({ id }) => id)).toEqual(["state-filter"]);
  });

  it("has no filters for a dashboard without them", () => {
    const sketch = buildDashboardSketch(
      createDashboard({ parameters: undefined }),
    );

    expect(sketch.parameters).toEqual([]);
  });

  it.each([
    { width: "fixed", isFixedWidth: true },
    { width: "full", isFixedWidth: false },
  ] as const)(
    "is fixed width: $isFixedWidth for a $width dashboard",
    ({ width, isFixedWidth }) => {
      const sketch = buildDashboardSketch(createDashboard({ width }));

      expect(sketch.isFixedWidth).toBe(isFixedWidth);
    },
  );

  it("notes whether the dashboard has an edit history", () => {
    const edited = buildDashboardSketch(createDashboard());
    const neverEdited = buildDashboardSketch(
      createDashboard({ "last-edit-info": undefined }),
    );

    expect(edited.hasLastEditInfo).toBe(true);
    expect(neverEdited.hasLastEditInfo).toBe(false);
  });

  describe("cards", () => {
    it("places each card where the dashboard has it, in the dashboard's order", () => {
      const sketch = buildDashboardSketch(createDashboard());

      expect(
        sketch.cards.map(({ tabId, col, row, size_x, size_y }) => ({
          tabId,
          col,
          row,
          size_x,
          size_y,
        })),
      ).toEqual([
        { tabId: OVERVIEW_TAB_ID, col: 0, row: 0, size_x: 24, size_y: 1 },
        { tabId: OVERVIEW_TAB_ID, col: 0, row: 1, size_x: 12, size_y: 6 },
        { tabId: DETAILS_TAB_ID, col: 12, row: 1, size_x: 6, size_y: 3 },
      ]);
    });

    it("puts a card on no tab when the dashboard has no tabs", () => {
      const sketch = buildDashboardSketch(
        createDashboard({
          tabs: [],
          dashcards: [createMockDashboardCard({ dashboard_tab_id: null })],
        }),
      );

      expect(sketch.cards).toEqual([expect.objectContaining({ tabId: null })]);
    });

    it("tells chart, heading and text cards apart", () => {
      const sketch = buildDashboardSketch(createDashboard());

      expect(sketch.cards.map(({ kind }) => kind)).toEqual([
        "heading",
        "chart",
        "text",
      ]);
    });

    it("notes a chart card's visualization type and its title as filler", () => {
      const sketch = buildDashboardSketch(createDashboard());

      expect(sketch.cards[1]).toMatchObject({
        kind: "chart",
        display: "line",
        lines: ["Xxxxxx xx Xxxxx"],
      });
    });

    it("uses the title a chart card was given on the dashboard over its question's name", () => {
      const sketch = buildDashboardSketch(
        createDashboard({
          dashcards: [
            createMockDashboardCard({
              card: createMockCard({ name: "Orders by Month" }),
              visualization_settings: { "card.title": "Q3" },
            }),
          ],
        }),
      );

      expect(sketch.cards[0].lines).toEqual(["X0"]);
    });

    it("has no title line for a chart card without a title", () => {
      const sketch = buildDashboardSketch(
        createDashboard({
          dashcards: [
            createMockDashboardCard({ card: createMockCard({ name: "" }) }),
          ],
        }),
      );

      expect(sketch.cards[0].lines).toEqual([]);
    });

    it("has one filler line for a heading card", () => {
      const sketch = buildDashboardSketch(createDashboard());

      expect(sketch.cards[0].lines).toEqual(["Xxxxx Xxxxxxx"]);
    });

    it("has one filler line per line of a text card, blank lines included", () => {
      const sketch = buildDashboardSketch(createDashboard());

      expect(sketch.cards[2].lines).toEqual([
        "Xxxx xx xxxxx",
        "",
        "Xxxxx xxx xx 00%",
      ]);
    });

    it("keeps no more than the first 12 lines of a text card", () => {
      const text = Array.from({ length: 30 }, () => "line").join("\n");
      const sketch = buildDashboardSketch(
        createDashboard({
          dashcards: [createMockTextDashboardCard({ text })],
        }),
      );

      expect(sketch.cards[0].lines).toEqual(Array(12).fill("xxxx"));
    });

    it("keeps no more than the first 40 characters of a line of text", () => {
      const sketch = buildDashboardSketch(
        createDashboard({
          dashcards: [createMockTextDashboardCard({ text: "a".repeat(500) })],
        }),
      );

      expect(sketch.cards[0].lines).toEqual(["x".repeat(40)]);
    });

    it("has no lines' worth of content for a text card without text", () => {
      const sketch = buildDashboardSketch(
        createDashboard({
          dashcards: [createMockTextDashboardCard({ text: "" })],
        }),
      );

      expect(sketch.cards[0].lines).toEqual([""]);
    });
  });

  it("holds none of the dashboard's text", () => {
    const stored = JSON.stringify(buildDashboardSketch(createDashboard()));

    expect(stored).not.toMatch(
      /Quarterly|Revenue|2024|Overview|Deep dive|Customer|Created|North|America|Orders|Month|Read me|Sales|12%/i,
    );
  });
});

describe("DASHBOARD_SKETCH_MEMORY", () => {
  it("accepts a sketch read back from storage", () => {
    const sketch = buildDashboardSketch(createDashboard());

    expect(validate(roundTrip(sketch))).toEqual(sketch);
  });

  it("accepts the sketch of a dashboard with no tabs, filters or cards", () => {
    const sketch = buildDashboardSketch(
      createDashboard({ name: "", tabs: [], parameters: [], dashcards: [] }),
    );

    expect(validate(roundTrip(sketch))).toEqual(sketch);
  });

  describe("rejects an entry that isn't a sketch", () => {
    const sketch = buildDashboardSketch(createDashboard());
    const [tab] = sketch.tabs;
    const [parameter] = sketch.parameters;
    const [card] = sketch.cards;

    const withoutKey = (value: object, key: string) =>
      Object.fromEntries(Object.entries(value).filter(([k]) => k !== key));

    it.each<[string, unknown]>([
      ["null", null],
      ["a string", "sketch"],
      ["a list", [sketch]],
      ["no title", withoutKey(sketch, "title")],
      ["a title that isn't text", { ...sketch, title: 42 }],
      ["a width flag that isn't a boolean", { ...sketch, isFixedWidth: "no" }],
      ["no edit history flag", withoutKey(sketch, "hasLastEditInfo")],
      ["no tabs", withoutKey(sketch, "tabs")],
      ["tabs that aren't a list", { ...sketch, tabs: { 0: tab } }],
      ["a tab without an id", { ...sketch, tabs: [withoutKey(tab, "id")] }],
      [
        "a tab whose id isn't a number",
        { ...sketch, tabs: [{ ...tab, id: "100" }] },
      ],
      ["a tab without a name", { ...sketch, tabs: [withoutKey(tab, "name")] }],
      ["no filters", withoutKey(sketch, "parameters")],
      [
        "a filter whose id isn't text",
        { ...sketch, parameters: [{ ...parameter, id: 7 }] },
      ],
      [
        "a filter without a name",
        { ...sketch, parameters: [withoutKey(parameter, "name")] },
      ],
      ["no cards", withoutKey(sketch, "cards")],
      ["cards that aren't a list", { ...sketch, cards: "none" }],
      [
        "a card of an unknown kind",
        { ...sketch, cards: [{ ...card, kind: "image" }] },
      ],
      [
        "a card without a kind",
        { ...sketch, cards: [withoutKey(card, "kind")] },
      ],
      [
        "a card without a tab",
        { ...sketch, cards: [withoutKey(card, "tabId")] },
      ],
      [
        "a card whose tab isn't a number",
        { ...sketch, cards: [{ ...card, tabId: "100" }] },
      ],
      [
        "a card without a column",
        { ...sketch, cards: [withoutKey(card, "col")] },
      ],
      ["a card without a row", { ...sketch, cards: [withoutKey(card, "row")] }],
      [
        "a card whose width isn't a number",
        { ...sketch, cards: [{ ...card, size_x: "24" }] },
      ],
      [
        "a card without a height",
        { ...sketch, cards: [withoutKey(card, "size_y")] },
      ],
      [
        "a card whose visualization type isn't text",
        { ...sketch, cards: [{ ...card, display: 3 }] },
      ],
      [
        "a card without lines",
        { ...sketch, cards: [withoutKey(card, "lines")] },
      ],
      [
        "a card whose lines aren't text",
        { ...sketch, cards: [{ ...card, lines: [1, 2] }] },
      ],
    ])("%s", (_description, entry) => {
      expect(() => validate(entry)).toThrow();
    });
  });
});

describe("getSketchTabCards", () => {
  const sketch = buildDashboardSketch(createDashboard());

  it("returns the cards on the tab", () => {
    expect(
      getSketchTabCards(sketch, OVERVIEW_TAB_ID).map(({ kind }) => kind),
    ).toEqual(["heading", "chart"]);
    expect(
      getSketchTabCards(sketch, DETAILS_TAB_ID).map(({ kind }) => kind),
    ).toEqual(["text"]);
  });

  it("returns no cards for a tab the dashboard doesn't have", () => {
    expect(getSketchTabCards(sketch, 999)).toEqual([]);
  });

  it("returns every card when the dashboard has no tabs", () => {
    const untabbed = buildDashboardSketch(
      createDashboard({
        tabs: [],
        dashcards: [
          createMockDashboardCard({ id: 1, dashboard_tab_id: null }),
          createMockDashboardCard({ id: 2, dashboard_tab_id: null }),
        ],
      }),
    );

    expect(getSketchTabCards(untabbed, null)).toEqual(untabbed.cards);
    expect(getSketchTabCards(untabbed, null)).toHaveLength(2);
  });
});
