import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";
import { createMockTokenFeatures } from "metabase-types/api/mocks";

import { DatasetsListItem } from "./DatasetsListItem";

const setup = ({ selected }: { selected: boolean }) => {
  const storeInitialState = createMockState({
    settings: mockSettings({
      "token-features": createMockTokenFeatures({
        content_verification: true,
      }),
    }),
  });
  setupEnterpriseOnlyPlugin("content_verification");
  setupEnterpriseOnlyPlugin("moderation");

  renderWithProviders(
    <DatasetsListItem
      selected={selected}
      item={{
        id: "card:1",
        sourceId: 1,
        type: "card",
        name: "Verified Orders",
        display: "bar",
        moderated_status: "verified",
      }}
    />,
    { storeInitialState },
  );
};

describe("DatasetsListItem (EE)", () => {
  it("draws verification icon in button label color when selected", () => {
    setup({ selected: true });

    expect(screen.getByLabelText("verified_filled icon")).toHaveStyle({
      color: "inherit",
    });
  });

  it("draws verification icon in brand color when not selected", () => {
    setup({ selected: false });

    expect(screen.getByLabelText("verified_filled icon")).not.toHaveStyle({
      color: "inherit",
    });
  });
});
