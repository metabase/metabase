import userEvent from "@testing-library/user-event";

import {
  findRequests,
  setupNullGetUserKeyValueEndpoints,
  setupUserKeyValueEndpoints,
} from "__support__/server-mocks";
import { renderWithProviders, screen, waitFor } from "__support__/ui";
import { Route } from "metabase/router";
import { createMockUser } from "metabase-types/api/mocks";

import { UpsellBanner, type UpsellBannerProps } from "./UpsellBanner";

// `metabase/analytics` is auto-mocked for every test (see `__support__/mocks`).
const { trackSchemaEvent: mockTrackSchemaEvent } = jest.requireMock<{
  trackSchemaEvent: jest.Mock;
}>("metabase/analytics");

function setup(
  props: UpsellBannerProps,
  options?: {
    userHasSeen?: boolean;
  },
) {
  const finalOptions = {
    userHasSeen: false,
    ...options,
  };

  setupUserKeyValueEndpoints({
    namespace: "user_acknowledgement",
    key: `upsell-${props.campaign}`,
    value: finalOptions.userHasSeen,
  });

  return renderWithProviders(
    <>
      <Route path="/internal-link" element={<div>Internal link content</div>} />
      <Route
        path="/"
        element={<UpsellBanner {...props}>{props.children}</UpsellBanner>}
      />
    </>,
    {
      storeInitialState: {
        currentUser: createMockUser({ is_superuser: true }),
      },
      withRouter: true,
      initialRoute: "/",
    },
  );
}

describe("UpsellsBanner > Upsell Banner", () => {
  it("should render an in-app link for an internalLink upsellAction", async () => {
    setup({
      upsellAction: { kind: "internalLink", to: "/internal-link" },
      buttonText: "Test link text",
      title: "Test title",
      campaign: "test-campaign",
      location: "test-location",
      children: "Banner content",
    });

    await userEvent.click(screen.getByText("Test link text"));
    await waitFor(() => {
      expect(screen.getByText("Internal link content")).toBeInTheDocument();
    });
  });

  it("should call onClick for an action upsellAction", async () => {
    const onClick = jest.fn();
    setup({
      buttonText: "Test button text",
      title: "Test title",
      campaign: "test-campaign",
      location: "test-location",
      children: "Banner content",
      upsellAction: { kind: "callback", onClick },
    });

    await userEvent.click(
      screen.getByRole("button", { name: "Test button text" }),
    );

    expect(onClick).toHaveBeenCalled();
  });

  it("should render a link to the url for an externalLink upsellAction", () => {
    setup({
      buttonText: "Test link text",
      title: "Test title",
      campaign: "test-campaign",
      location: "test-location",
      upsellAction: {
        kind: "externalLink",
        url: "https://www.metabase.com/upgrade",
      },
    });

    expect(
      screen.getByRole("link", { name: "Test link text" }),
    ).toHaveAttribute("href", "https://www.metabase.com/upgrade");
  });

  it("should track views and clicks", async () => {
    mockTrackSchemaEvent.mockClear();
    setup({
      buttonText: "Test button text",
      title: "Test title",
      campaign: "test-campaign",
      location: "test-location",
      upsellAction: { kind: "callback", onClick: jest.fn() },
    });

    expect(mockTrackSchemaEvent).toHaveBeenCalledTimes(1);
    expect(mockTrackSchemaEvent).toHaveBeenCalledWith("upsell", {
      event: "upsell_viewed",
      promoted_feature: "test-campaign",
      upsell_location: "test-location",
    });

    await userEvent.click(
      screen.getByRole("button", { name: "Test button text" }),
    );
    expect(mockTrackSchemaEvent).toHaveBeenCalledTimes(2);
    expect(mockTrackSchemaEvent).toHaveBeenLastCalledWith("upsell", {
      event: "upsell_clicked",
      promoted_feature: "test-campaign",
      upsell_location: "test-location",
    });
  });
});

describe("UpsellsBanner > Upsell Wrapper Dismissible", () => {
  it("should show a component when dismissible is false", async () => {
    setup({
      buttonText: "Test button text",
      title: "Test title",
      campaign: "test-campaign",
      location: "test-location",
      upsellAction: {
        kind: "externalLink",
        url: "https://test-store.metabase.com",
      },
      children: "Banner content",
    });

    await waitFor(() => {
      expect(screen.getByText("Test title")).toBeInTheDocument();
    });
  });

  it("should show a component with dismiss button when dismissible is true", async () => {
    const campaignName = "custom-campaign";
    setup({
      dismissible: true,
      campaign: campaignName,
      title: "Test title",
      buttonText: "Test button text",
      upsellAction: {
        kind: "externalLink",
        url: "https://test-store.metabase.com",
      },
      location: "test-location",
      children: "Banner content",
    });

    await waitFor(() => {
      expect(
        screen.getByRole("button", { name: "Dismiss banner" }),
      ).toBeInTheDocument();
    });

    await userEvent.click(
      screen.getByRole("button", { name: "Dismiss banner" }),
    );

    const puts = await waitFor(async () => {
      const puts = await findRequests("PUT");
      expect(puts).toHaveLength(1);
      return puts;
    });

    expect(puts[0].url).toBe(
      `http://localhost/api/user-key-value/namespace/user_acknowledgement/key/upsell-${campaignName}`,
    );
  });

  it("should show a dismissible banner when the acknowledgement key does not exist yet", async () => {
    // A brand-new user has no acknowledgement stored, so the API responds with
    // an empty body that resolves to `null`. The banner must still show.
    setupNullGetUserKeyValueEndpoints();

    renderWithProviders(
      <Route
        path="/"
        element={
          <UpsellBanner
            dismissible
            campaign="fresh-campaign"
            location="test-location"
            title="Fresh title"
            buttonText="Test button text"
            upsellAction={{
              kind: "externalLink",
              url: "https://test-store.metabase.com",
            }}
          >
            Banner content
          </UpsellBanner>
        }
      />,
      {
        storeInitialState: {
          currentUser: createMockUser({ is_superuser: true }),
        },
        withRouter: true,
        initialRoute: "/",
      },
    );

    await waitFor(() => {
      expect(screen.getByText("Fresh title")).toBeInTheDocument();
    });
    expect(
      screen.getByRole("button", { name: "Dismiss banner" }),
    ).toBeInTheDocument();
  });

  it("should hide component when it has been dismissed", async () => {
    setup(
      {
        campaign: "custom-campaign-1",
        location: "test-location",
        dismissible: true,
        title: "Test title 1",
        buttonText: "Test button text 1",
        upsellAction: {
          kind: "externalLink",
          url: "https://test-store.metabase.com",
        },
        children: "Banner content 1",
      },
      {
        userHasSeen: true,
      },
    );
    setup(
      {
        campaign: "custom-campaign-2",
        location: "test-location",
        dismissible: true,
        title: "Test title 2",
        buttonText: "Test button text 2",
        upsellAction: {
          kind: "externalLink",
          url: "https://test-store.metabase.com",
        },
        children: "Banner content 2",
      },
      {
        userHasSeen: false,
      },
    );

    await waitFor(() => {
      expect(screen.getByText("Test title 2")).toBeInTheDocument();
    });

    expect(screen.queryByText("Test title 1")).not.toBeInTheDocument();
  });
});
