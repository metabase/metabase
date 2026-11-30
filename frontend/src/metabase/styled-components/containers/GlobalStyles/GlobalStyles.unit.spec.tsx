import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders } from "__support__/ui";
import type { FontFile } from "metabase-types/api";

import { GlobalStyles } from "./GlobalStyles";

const SITE_URL = "https://example.com/CAPITALS.Analytics";

type SetupOpts = {
  fontFiles?: FontFile[];
};

const setup = ({ fontFiles = [] }: SetupOpts = {}) => {
  renderWithProviders(<GlobalStyles />, {
    storeInitialState: createMockState({
      settings: mockSettings({
        "site-url": SITE_URL,
        "application-font": "Lato",
        "application-font-files": fontFiles,
      }),
    }),
  });

  const sheets = document.head.querySelectorAll(
    "style[data-global-style-sheet]",
  );
  return Array.from(sheets, (sheet) => sheet.textContent).join("\n");
};

describe("GlobalStyles", () => {
  it("leaves the bundled font urls to the built stylesheet instead of building them from the site url (metabase#82893)", () => {
    const styles = setup();

    expect(styles).toContain('--mb-default-font-family: "Lato"');
    expect(styles).not.toContain("@font-face");
    expect(styles.toLowerCase()).not.toContain("capitals.analytics");
  });

  it("keeps the url of a custom font file as written", () => {
    const src = `${SITE_URL}/app/fonts/Custom.woff2`;
    const styles = setup({
      fontFiles: [{ src, fontWeight: 400, fontFormat: "woff2" }],
    });

    expect(styles).toContain(`url(${src})`);
  });
});
