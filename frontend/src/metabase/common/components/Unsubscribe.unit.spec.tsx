import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupUndoUnsubscribeFromNotificationByEmailEndpoint,
  setupUnsubscribeFromNotificationByEmailEndpoint,
} from "__support__/server-mocks/notification";
import type { MockResponse } from "__support__/server-mocks/types";
import { mockSettings } from "__support__/settings";
import { act, renderWithProviders, screen } from "__support__/ui";
import { Route } from "metabase/router";
import { defer } from "metabase/utils/promise";
import type {
  IllustrationSettingValue,
  UndoUnsubscribeResponse,
  UnsubscribeResponse,
} from "metabase-types/api";
import { createMockTokenFeatures } from "metabase-types/api/mocks";

import { UnsubscribePage } from "./Unsubscribe";

jest.mock("metabase/common/components/LighthouseIllustration", () => ({
  LighthouseIllustration: () => <div data-testid="lighthouse-illustration" />,
}));

const ILLUSTRATION_URL =
  "api/session/illustration/login-page-illustration-custom?v=0123456789abcdef";

const UNDO_RESPONSE = {
  status: "success",
  title: "Orders alert",
} satisfies UndoUnsubscribeResponse;

const UNSUBSCRIBE_RESPONSE = {
  ...UNDO_RESPONSE,
  undo_token: "undo-token",
} satisfies UnsubscribeResponse;

type LinkType = "pulse-id" | "notification-handler-id";

const ENDPOINT = "/api/notification/unsubscribe";
const PULSE_ENDPOINT = "/api/pulse/unsubscribe";

interface SetupOpts {
  loginPageIllustration?: IllustrationSettingValue;
  linkType?: LinkType;
  query?: string;
  status?: number;
  unsubscribeResponse?: MockResponse<UnsubscribeResponse>;
  undoResponse?: MockResponse<UndoUnsubscribeResponse | string>;
  undoStatus?: number;
}

const setup = ({
  loginPageIllustration = "default",
  linkType = "pulse-id",
  query = `hash=hash&email=recipient%40example.com&${linkType}=1`,
  status = 200,
  unsubscribeResponse = UNSUBSCRIBE_RESPONSE,
  undoResponse = UNDO_RESPONSE,
  undoStatus = 200,
}: SetupOpts = {}) => {
  const settings = mockSettings({
    // A non-SVG data URI renders without a fetch of the whitelabel logo
    "application-logo-url": "data:image/png;base64,iVBORw0KGgo=",
    "login-page-illustration": loginPageIllustration,
    "login-page-illustration-custom": ILLUSTRATION_URL,
    "token-features": createMockTokenFeatures({ whitelabel: true }),
  });
  setupEnterpriseOnlyPlugin("whitelabel");
  setupUnsubscribeFromNotificationByEmailEndpoint(unsubscribeResponse, {
    status,
  });
  setupUndoUnsubscribeFromNotificationByEmailEndpoint(undoResponse, {
    status: undoStatus,
  });

  renderWithProviders(
    <Route path="/unsubscribe" element={<UnsubscribePage />} />,
    {
      withRouter: true,
      initialRoute: `/unsubscribe?${query}`,
      storeInitialState: { settings },
    },
  );
};

describe("UnsubscribePage (EE with whitelabel)", () => {
  it("should show a custom login page illustration", async () => {
    setup({ loginPageIllustration: "custom" });

    expect(
      await screen.findByRole("button", { name: "Confirm unsubscribe" }),
    ).toBeInTheDocument();
    expect(screen.getByTestId("unsubscribe-page-illustration")).toHaveStyle({
      backgroundImage: `url("${ILLUSTRATION_URL}")`,
    });
  });

  it("should show the lighthouse illustration by default", async () => {
    setup({ loginPageIllustration: "default" });

    expect(
      await screen.findByRole("button", { name: "Confirm unsubscribe" }),
    ).toBeInTheDocument();
    expect(screen.getByTestId("lighthouse-illustration")).toBeInTheDocument();
  });

  it("should not show an illustration when it is turned off", async () => {
    setup({ loginPageIllustration: "none" });

    expect(
      await screen.findByRole("button", { name: "Confirm unsubscribe" }),
    ).toBeInTheDocument();
    expect(
      screen.queryByTestId("unsubscribe-page-illustration"),
    ).not.toBeInTheDocument();
    expect(
      screen.queryByTestId("lighthouse-illustration"),
    ).not.toBeInTheDocument();
  });
});

describe.each(["pulse-id", "notification-handler-id"] as const)(
  "UnsubscribePage (%s link)",
  (linkType) => {
    const endpoint = ENDPOINT;

    it("requires confirmation before unsubscribing (metabase#83690)", async () => {
      const unsubscribeResponse = jest
        .fn(
          (): UnsubscribeResponse => ({
            ...UNSUBSCRIBE_RESPONSE,
            undo_token: "second-undo-token",
          }),
        )
        .mockReturnValueOnce(UNSUBSCRIBE_RESPONSE);
      setup({ linkType, unsubscribeResponse });

      await screen.findByRole("button", { name: "Confirm unsubscribe" });
      expect(
        screen.getByText("Unsubscribe from these emails?"),
      ).toBeInTheDocument();
      expect(screen.getByText("recipient@example.com")).toBeInTheDocument();
      expect(fetchMock.callHistory.calls(`path:${endpoint}`)).toHaveLength(0);
      expect(fetchMock.callHistory.calls(`path:${endpoint}/undo`)).toHaveLength(
        0,
      );

      await userEvent.click(
        screen.getByRole("button", { name: "Confirm unsubscribe" }),
      );
      expect(
        await screen.findByText('You\'ve unsubscribed from "Orders alert".'),
      ).toBeInTheDocument();
      expect(fetchMock.callHistory.calls(`path:${endpoint}`)).toHaveLength(1);
      const body: unknown = await fetchMock.callHistory
        .lastCall(`path:${endpoint}`)
        ?.request?.json();
      expect(body).toEqual({
        hash: "hash",
        email: "recipient@example.com",
        [linkType]: "1",
      });

      await userEvent.click(screen.getByRole("button", { name: "Undo" }));
      expect(
        await screen.findByText('You\'re subscribed to "Orders alert" again.'),
      ).toBeInTheDocument();
      expect(fetchMock.callHistory.calls(`path:${endpoint}/undo`)).toHaveLength(
        1,
      );
      const undoBody: unknown = await fetchMock.callHistory
        .lastCall(`path:${endpoint}/undo`)
        ?.request?.json();
      expect(undoBody).toEqual({ undo_token: "undo-token" });

      await userEvent.click(
        screen.getByRole("button", { name: "Unsubscribe" }),
      );
      expect(
        await screen.findByText(/You've unsubscribed/),
      ).toBeInTheDocument();
      expect(fetchMock.callHistory.calls(`path:${endpoint}`)).toHaveLength(2);

      await userEvent.click(screen.getByRole("button", { name: "Undo" }));
      expect(
        await screen.findByText('You\'re subscribed to "Orders alert" again.'),
      ).toBeInTheDocument();
      expect(fetchMock.callHistory.calls(`path:${endpoint}/undo`)).toHaveLength(
        2,
      );
      const secondUndoBody: unknown = await fetchMock.callHistory
        .lastCall(`path:${endpoint}/undo`)
        ?.request?.json();
      expect(secondUndoBody).toEqual({ undo_token: "second-undo-token" });
      expect(
        fetchMock.callHistory.calls(`path:${PULSE_ENDPOINT}`),
      ).toHaveLength(0);
      expect(
        fetchMock.callHistory.calls(`path:${PULSE_ENDPOINT}/undo`),
      ).toHaveLength(0);
    });

    it("hides subscription actions while unsubscribe is pending", async () => {
      const response = defer<UnsubscribeResponse>();
      setup({
        linkType,
        unsubscribeResponse: () => response.promise,
      });

      await userEvent.click(
        await screen.findByRole("button", { name: "Confirm unsubscribe" }),
      );

      expect(await screen.findByText("Loading...")).toBeInTheDocument();
      expect(
        screen.queryByRole("button", {
          name: /^(Confirm unsubscribe|Undo|Unsubscribe)$/,
        }),
      ).not.toBeInTheDocument();
      expect(screen.queryByText(/You've unsubscribed/)).not.toBeInTheDocument();
      expect(fetchMock.callHistory.calls(`path:${endpoint}`)).toHaveLength(1);
      expect(fetchMock.callHistory.calls(`path:${endpoint}/undo`)).toHaveLength(
        0,
      );

      act(() => response.resolve(UNSUBSCRIBE_RESPONSE));

      expect(
        await screen.findByText('You\'ve unsubscribed from "Orders alert".'),
      ).toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Undo" })).toBeInTheDocument();
      expect(screen.queryByText("Loading...")).not.toBeInTheDocument();
      expect(fetchMock.callHistory.calls(`path:${endpoint}`)).toHaveLength(1);
    });

    it("hides subscription actions while Undo is pending", async () => {
      const response = defer<UndoUnsubscribeResponse>();
      setup({ linkType, undoResponse: () => response.promise });

      await userEvent.click(
        await screen.findByRole("button", { name: "Confirm unsubscribe" }),
      );
      await userEvent.click(
        await screen.findByRole("button", { name: "Undo" }),
      );

      expect(await screen.findByText("Loading...")).toBeInTheDocument();
      expect(
        screen.queryByRole("button", {
          name: /^(Confirm unsubscribe|Undo|Unsubscribe)$/,
        }),
      ).not.toBeInTheDocument();
      expect(screen.queryByText(/You've unsubscribed/)).not.toBeInTheDocument();
      expect(screen.queryByText(/You're subscribed/)).not.toBeInTheDocument();
      expect(fetchMock.callHistory.calls(`path:${endpoint}`)).toHaveLength(1);
      expect(fetchMock.callHistory.calls(`path:${endpoint}/undo`)).toHaveLength(
        1,
      );

      act(() => response.resolve(UNDO_RESPONSE));

      expect(
        await screen.findByText('You\'re subscribed to "Orders alert" again.'),
      ).toBeInTheDocument();
      expect(
        screen.getByRole("button", { name: "Unsubscribe" }),
      ).toBeInTheDocument();
      expect(screen.queryByText("Loading...")).not.toBeInTheDocument();
      expect(fetchMock.callHistory.calls(`path:${endpoint}/undo`)).toHaveLength(
        1,
      );
    });

    it.each([
      {
        reason: "the Undo token has expired",
        status: 400,
        error: "Invalid undo token.",
      },
      {
        reason: "the Undo request fails",
        status: 500,
        error: "Internal server error.",
      },
    ])("shows an error when $reason", async ({ status, error }) => {
      setup({ linkType, undoStatus: status, undoResponse: error });

      await userEvent.click(
        await screen.findByRole("button", { name: "Confirm unsubscribe" }),
      );
      await userEvent.click(
        await screen.findByRole("button", { name: "Undo" }),
      );

      expect(await screen.findByLabelText("error message")).toBeInTheDocument();
      expect(screen.queryByText(/You're subscribed/)).not.toBeInTheDocument();
      expect(screen.queryByText(/You've unsubscribed/)).not.toBeInTheDocument();
      expect(fetchMock.callHistory.calls(`path:${endpoint}`)).toHaveLength(1);
      expect(fetchMock.callHistory.calls(`path:${endpoint}/undo`)).toHaveLength(
        1,
      );
    });

    it("shows an error if the confirmed unsubscribe fails", async () => {
      setup({ linkType, status: 500 });
      await userEvent.click(
        await screen.findByRole("button", { name: "Confirm unsubscribe" }),
      );
      expect(await screen.findByLabelText("error message")).toBeInTheDocument();
      expect(screen.queryByText(/You've unsubscribed/)).not.toBeInTheDocument();
    });
  },
);

describe("UnsubscribePage invalid links", () => {
  it("shows an error when the server rejects a malformed pulse-id", async () => {
    setup({
      query: "hash=459a8e9f8d9e&email=non-user%40example.com&pulse-id=f",
      status: 400,
    });

    await userEvent.click(
      await screen.findByRole("button", { name: "Confirm unsubscribe" }),
    );

    expect(await screen.findByLabelText("error message")).toBeInTheDocument();
    const body: unknown = await fetchMock.callHistory
      .lastCall(`path:${ENDPOINT}`)
      ?.request?.json();
    expect(body).toEqual({
      hash: "459a8e9f8d9e",
      email: "non-user@example.com",
      "pulse-id": "f",
    });
    expect(screen.queryByText(/You've unsubscribed/)).not.toBeInTheDocument();
  });

  it("shows an error when a valid pulse-id link has no notification", async () => {
    setup({ status: 404 });

    await userEvent.click(
      await screen.findByRole("button", { name: "Confirm unsubscribe" }),
    );

    expect(await screen.findByLabelText("error message")).toBeInTheDocument();
    expect(fetchMock.callHistory.calls(`path:${ENDPOINT}`)).toHaveLength(1);
    expect(screen.queryByText(/You've unsubscribed/)).not.toBeInTheDocument();
  });

  it.each([
    "email=recipient%40example.com&pulse-id=1",
    "hash=hash&pulse-id=1",
    "hash=hash&email=recipient%40example.com",
  ])("rejects missing parameters: %s", async (query) => {
    setup({ query });
    expect(await screen.findByLabelText("error page")).toBeInTheDocument();
    expect(fetchMock.callHistory.calls(`path:${ENDPOINT}`)).toHaveLength(0);
    expect(
      screen.queryByRole("button", { name: "Confirm unsubscribe" }),
    ).not.toBeInTheDocument();
  });
});
