import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import { mockSettings } from "__support__/settings";
import { renderWithProviders, screen } from "__support__/ui";
import {
  createMockTokenFeatures,
  createMockUser,
  createMockVersion,
} from "metabase-types/api/mocks";

import { UpgradeBanner } from "./UpgradeBanner";

type SetupOpts = {
  showMetabaseLinks: boolean;
  isAdmin?: boolean;
};

const setup = ({ showMetabaseLinks, isAdmin = false }: SetupOpts) => {
  const settings = mockSettings({
    "show-metabase-links": showMetabaseLinks,
    "token-features": createMockTokenFeatures({ whitelabel: true }),
    version: createMockVersion({ tag: "v1.59.3" }),
  });
  setupEnterpriseOnlyPlugin("whitelabel");

  renderWithProviders(<UpgradeBanner targetVersion="v1.59.8" />, {
    storeInitialState: {
      settings,
      currentUser: createMockUser({
        is_superuser: isAdmin,
        permissions: { can_access_monitoring: !isAdmin },
      }),
    },
  });
};

describe("UpgradeBanner", () => {
  it("links to the latest upgrade instructions, not the running version's", () => {
    setup({ showMetabaseLinks: true });

    expect(screen.getByTestId("upgrade-banner")).toBeInTheDocument();
    expect(
      screen.getByRole("link", { name: /View upgrade instructions/ }),
    ).toHaveAttribute(
      "href",
      expect.stringContaining(
        "/docs/latest/installation-and-operation/upgrading-metabase",
      ),
    );
  });

  it("hides the link from non-admins on white-label instances", () => {
    setup({ showMetabaseLinks: false });

    expect(screen.getByTestId("upgrade-banner")).toBeInTheDocument();
    expect(
      screen.queryByRole("link", { name: /View upgrade instructions/ }),
    ).not.toBeInTheDocument();
  });

  it("keeps the link for admins on white-label instances", () => {
    setup({ showMetabaseLinks: false, isAdmin: true });

    expect(
      screen.getByRole("link", { name: /View upgrade instructions/ }),
    ).toBeInTheDocument();
  });
});
