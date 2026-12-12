import { screen } from "__support__/ui";

import { setup } from "./setup.spec";

describe("PreviewGrid (EE with content translation)", () => {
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
