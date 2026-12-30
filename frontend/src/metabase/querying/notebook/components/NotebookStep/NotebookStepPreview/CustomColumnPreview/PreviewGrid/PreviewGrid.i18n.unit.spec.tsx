import { setupTranslateContentStringSpy } from "__support__/content-translation";
import { mockGetBoundingClientRect, screen } from "__support__/ui";
import {
  type ContentTranslationTestSetupOptions,
  setupForContentTranslationTest,
} from "metabase/content-translation/test-utils";
import { reinitialize } from "metabase/plugins";
import type { RawSeries } from "metabase-types/api";
import {
  createMockCard,
  createMockColumn,
  createMockDatasetData,
} from "metabase-types/api/mocks";

import { PreviewGrid } from "./PreviewGrid";

const SERIES: RawSeries = [
  {
    card: createMockCard({ display: "table" }),
    data: createMockDatasetData({
      cols: [
        createMockColumn({
          name: "CATEGORY",
          display_name: "Category",
          base_type: "type/Text",
          effective_type: "type/Text",
          field_ref: ["field", 1, null],
        }),
        createMockColumn({
          name: "PRICE",
          display_name: "Products → Price",
          base_type: "type/Float",
          effective_type: "type/Float",
          field_ref: ["field", 2, { "join-alias": "Products" }],
        }),
        createMockColumn({
          name: "Label",
          display_name: "Label",
          base_type: "type/Text",
          effective_type: "type/Text",
          field_ref: ["expression", "Label"],
        }),
      ],
      rows: [["Gizmo", 25.1, "Gizmo label"]],
    }),
  },
];

function setup(options: ContentTranslationTestSetupOptions = {}) {
  mockGetBoundingClientRect({ height: 1000 });
  return setupForContentTranslationTest({
    ...options,
    component: <PreviewGrid series={SERIES} calculatedStart={2} />,
  });
}

describe("PreviewGrid > content translation", () => {
  const getContentTranslatorSpy = setupTranslateContentStringSpy();

  // so that the OSS case runs without the enterprise plugin
  afterEach(reinitialize);

  it("shows the untranslated column titles and values in OSS", async () => {
    setup();

    expect(await screen.findByText("Category")).toBeInTheDocument();
    expect(screen.getByText("Label")).toBeInTheDocument();
    expect(screen.getByText("Gizmo")).toBeInTheDocument();
    expect(screen.getByText("Gizmo label")).toBeInTheDocument();
    expect(getContentTranslatorSpy()).not.toHaveBeenCalled();
  });

  it("translates the titles and values that the embedding dictionary lists, and keeps the others", async () => {
    setup({
      enterprisePlugins: ["content_translation"],
      tokenFeatures: { content_translation: true },
      staticallyEmbedded: true,
      dictionary: [
        { locale: "en", msgid: "Category", msgstr: "Kategorie" },
        { locale: "en", msgid: "Gizmo", msgstr: "Dingsbums" },
        { locale: "en", msgid: "Products", msgstr: "Produkte" },
        { locale: "en", msgid: "Price", msgstr: "Preis" },
      ],
    });

    expect(await screen.findByText("Kategorie")).toBeInTheDocument();
    expect(screen.getByText("Produkte → Preis")).toBeInTheDocument();
    expect(screen.getByText("Dingsbums")).toBeInTheDocument();
    expect(screen.getByText("Label")).toBeInTheDocument();
    expect(screen.getByText("Gizmo label")).toBeInTheDocument();
  });
});
