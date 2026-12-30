import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import { mockSettings } from "__support__/settings";
import { renderWithProviders, screen } from "__support__/ui";
import { createMockTokenFeatures } from "metabase-types/api/mocks";

import { AdvisoryList } from "./AdvisoryList";

type SetupOpts = {
  applicationName: string;
};

const setup = ({ applicationName }: SetupOpts) => {
  const settings = mockSettings({
    "application-name": applicationName,
    "token-features": createMockTokenFeatures({ whitelabel: true }),
  });
  setupEnterpriseOnlyPlugin("whitelabel");

  renderWithProviders(<AdvisoryList advisories={[]} />, {
    storeInitialState: { settings },
  });
};

describe("AdvisoryList", () => {
  it("names the white-labelled application in the empty state", () => {
    setup({ applicationName: "Acme Analytics" });

    expect(
      screen.getByText(
        "No known security issues that impact your Acme Analytics version",
      ),
    ).toBeInTheDocument();
  });
});
