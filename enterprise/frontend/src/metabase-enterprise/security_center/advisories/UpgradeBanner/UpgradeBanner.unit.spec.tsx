import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import { mockSettings } from "__support__/settings";
import { renderWithProviders, screen } from "__support__/ui";
import { createMockTokenFeatures } from "metabase-types/api/mocks";

import { UpgradeBanner } from "./UpgradeBanner";

type SetupOpts = {
  showMetabaseLinks: boolean;
};

const setup = ({ showMetabaseLinks }: SetupOpts) => {
  const settings = mockSettings({
    "show-metabase-links": showMetabaseLinks,
    "token-features": createMockTokenFeatures({ whitelabel: true }),
  });
  setupEnterpriseOnlyPlugin("whitelabel");

  renderWithProviders(<UpgradeBanner targetVersion="v1.59.8" />, {
    storeInitialState: { settings },
  });
};

describe("UpgradeBanner", () => {
  it("links to the upgrade instructions", () => {
    setup({ showMetabaseLinks: true });

    expect(screen.getByTestId("upgrade-banner")).toBeInTheDocument();
    expect(
      screen.getByRole("link", { name: /View upgrade instructions/ }),
    ).toBeInTheDocument();
  });

  it("hides the link on white-label instances", () => {
    setup({ showMetabaseLinks: false });

    expect(screen.getByTestId("upgrade-banner")).toBeInTheDocument();
    expect(
      screen.queryByRole("link", { name: /View upgrade instructions/ }),
    ).not.toBeInTheDocument();
  });
});
