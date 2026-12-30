import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";
import { reinitialize } from "metabase/plugins";
import { createMockTokenFeatures } from "metabase-types/api/mocks";

import { DataAppGuideContent } from "./DataAppGuideContent";

const SITE_URL = "https://mb.example.com/metabase";
const DOCS_LINK_NAME = "Getting started with data apps";

type SetupOpts = {
  siteUrl?: string;
  showMetabaseLinks?: boolean;
};

function setup({
  siteUrl = SITE_URL,
  showMetabaseLinks = true,
}: SetupOpts = {}) {
  const settings = mockSettings({
    "site-url": siteUrl,
    "show-metabase-links": showMetabaseLinks,
    "token-features": createMockTokenFeatures({ whitelabel: true }),
  });
  setupEnterpriseOnlyPlugin("whitelabel");

  renderWithProviders(<DataAppGuideContent />, {
    withRouter: true,
    storeInitialState: createMockState({ settings }),
  });
}

describe("DataAppGuideContent", () => {
  afterEach(() => {
    reinitialize();
  });

  it("uses the site URL, with its subpath, in the login command and the app address", () => {
    setup();

    expect(
      screen.getByText(
        `npm install -g @metabase/cli mb auth login --url ${SITE_URL}`,
      ),
    ).toBeInTheDocument();
    expect(screen.getByText(`${SITE_URL}/apps/<app-slug>`)).toBeInTheDocument();
  });

  it("uses the address in the browser when the site URL is not set", () => {
    setup({ siteUrl: "" });

    expect(
      screen.getByText(
        `npm install -g @metabase/cli mb auth login --url ${window.location.origin}`,
      ),
    ).toBeInTheDocument();
  });

  it("links to the getting started docs", () => {
    setup();

    expect(screen.getByRole("link", { name: DOCS_LINK_NAME })).toHaveAttribute(
      "href",
      "https://www.metabase.com/docs/latest/data-apps/getting-started?utm_source=product&utm_medium=docs&utm_campaign=data_apps&utm_content=data_app_guide-help&source_plan=pro-self-hosted",
    );
  });

  it("does not link to the docs when Metabase links are hidden", () => {
    setup({ showMetabaseLinks: false });

    expect(
      screen.queryByRole("link", { name: DOCS_LINK_NAME }),
    ).not.toBeInTheDocument();
    expect(
      screen.queryByRole("heading", { name: "Stuck?" }),
    ).not.toBeInTheDocument();
  });
});
