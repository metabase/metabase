import userEvent from "@testing-library/user-event";

import { renderWithProviders, screen } from "__support__/ui";
import { createMockUser } from "metabase-types/api/mocks";

import { UpsellBigCard } from "./UpsellBigCard";
import type { UpsellAction } from "./UpsellCta";

// `metabase/analytics` is auto-mocked for every test (see `__support__/mocks`).
const { trackSchemaEvent: mockTrackSchemaEvent } = jest.requireMock<{
  trackSchemaEvent: jest.Mock;
}>("metabase/analytics");

type SetupOpts = {
  upsellAction: UpsellAction;
};

const setup = ({ upsellAction }: SetupOpts) =>
  renderWithProviders(
    <UpsellBigCard
      title="Test title"
      buttonText="Upgrade"
      campaign="test-campaign"
      location="test-location"
      upsellAction={upsellAction}
    >
      Card content
    </UpsellBigCard>,
    {
      storeInitialState: {
        currentUser: createMockUser({ is_superuser: true }),
      },
    },
  );

describe("UpsellBigCard", () => {
  beforeEach(() => {
    mockTrackSchemaEvent.mockClear();
  });

  it("links to the given url", () => {
    setup({
      upsellAction: {
        kind: "externalLink",
        url: "https://www.metabase.com/upgrade",
      },
    });

    expect(screen.getByRole("link", { name: "Upgrade" })).toHaveAttribute(
      "href",
      "https://www.metabase.com/upgrade",
    );
    expect(
      screen.queryByRole("button", { name: "Upgrade" }),
    ).not.toBeInTheDocument();
  });

  it("calls onClick from a button", async () => {
    const onClick = jest.fn();
    setup({ upsellAction: { kind: "callback", onClick } });

    expect(
      screen.queryByRole("link", { name: "Upgrade" }),
    ).not.toBeInTheDocument();
    await userEvent.click(screen.getByRole("button", { name: "Upgrade" }));
    expect(onClick).toHaveBeenCalledTimes(1);
  });

  it("tracks views and clicks", async () => {
    setup({ upsellAction: { kind: "callback", onClick: jest.fn() } });

    expect(mockTrackSchemaEvent).toHaveBeenCalledTimes(1);
    expect(mockTrackSchemaEvent).toHaveBeenCalledWith("upsell", {
      event: "upsell_viewed",
      promoted_feature: "test-campaign",
      upsell_location: "test-location",
    });

    await userEvent.click(screen.getByRole("button", { name: "Upgrade" }));
    expect(mockTrackSchemaEvent).toHaveBeenCalledTimes(2);
    expect(mockTrackSchemaEvent).toHaveBeenLastCalledWith("upsell", {
      event: "upsell_clicked",
      promoted_feature: "test-campaign",
      upsell_location: "test-location",
    });
  });
});
