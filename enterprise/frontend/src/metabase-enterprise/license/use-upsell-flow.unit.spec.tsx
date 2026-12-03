import userEvent from "@testing-library/user-event";

import {
  countRequests,
  setupTokenActivationEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { act, renderWithProviders, screen, waitFor } from "__support__/ui";
import * as domUtils from "metabase/utils/dom";
import {
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";

import { useUpsellFlow } from "./use-upsell-flow";

const STORE_ORIGIN = "https://test-store.metabase.com";
const ORIGINAL_WINDOW_OPEN = window.open;

const TestCta = ({ label = "Upgrade" }: { label?: string }) => {
  const upsellAction = useUpsellFlow({
    campaign: "branding",
    location: "branding-upsell-admin-screen",
  });

  return (
    <div>
      {upsellAction.kind === "externalLink" && (
        <a href={upsellAction.url}>{label} link</a>
      )}
      {upsellAction.kind === "callback" && (
        <button onClick={upsellAction.onClick}>{label}</button>
      )}
    </div>
  );
};

type SetupOpts = {
  tokenActivation?: boolean;
  tokenActivationStatus?: number;
  isHosted?: boolean;
  storeWindowOpens?: boolean;
  labels?: string[];
  hasPaidPlan?: boolean;
  isAdmin?: boolean;
};

const setup = ({
  tokenActivation = true,
  tokenActivationStatus,
  isHosted = false,
  storeWindowOpens = true,
  labels = ["Upgrade"],
  hasPaidPlan = false,
  isAdmin = true,
}: SetupOpts = {}) => {
  const mockPostMessage = jest.fn(
    (_message: unknown, _targetOrigin: string) => undefined,
  );
  const mockWindowOpen = jest.fn((_url: string, _target: string) =>
    storeWindowOpens ? { postMessage: mockPostMessage } : null,
  );
  Object.defineProperty(window, "open", {
    value: mockWindowOpen,
    writable: true,
  });
  jest.spyOn(domUtils, "reload").mockImplementation(() => undefined);

  const state = createMockState({
    settings: mockSettings({
      "site-name": "Basemeta",
      "store-url": STORE_ORIGIN,
      "is-hosted?": isHosted,
      "token-features": createMockTokenFeatures({
        sso_jwt: hasPaidPlan,
        hosting: isHosted,
      }),
    }),
    currentUser: createMockUser({
      first_name: "John",
      last_name: "Coltrane",
      email: "john.coltrane@example.com",
      is_superuser: isAdmin,
    }),
  });
  setupTokenActivationEndpoint({
    success: tokenActivation,
    status: tokenActivationStatus,
  });

  const { unmount, store } = renderWithProviders(
    <div>
      {labels.map((label) => (
        <TestCta key={label} label={label} />
      ))}
    </div>,
    { storeInitialState: state, withUndos: true },
  );

  return { mockWindowOpen, mockPostMessage, store, unmount };
};

const sendMessage = ({
  origin = STORE_ORIGIN,
  source = "metabase-store",
  type = "license-token-created",
}: { origin?: string; source?: string; type?: string } = {}) =>
  act(() => {
    window.dispatchEvent(
      new MessageEvent("message", {
        origin,
        data: { type, source, payload: { licenseToken: "token-abc-123" } },
      }),
    );
  });

const sendTokenFromStore = () => sendMessage();

const flushRequests = () =>
  act(() => new Promise((resolve) => setTimeout(resolve, 0)));

describe("useUpsellFlow (enterprise)", () => {
  beforeEach(() => {
    window.name = "";
  });

  afterEach(() => {
    window.open = ORIGINAL_WINDOW_OPEN;
    window.history.replaceState(null, "", "/");
    jest.restoreAllMocks();
  });

  it("opens the upgrade modal on hosted instances without opening the store", async () => {
    const { mockWindowOpen, store } = setup({ isHosted: true });

    expect(screen.queryByText("Upgrade link")).not.toBeInTheDocument();
    await userEvent.click(screen.getByRole("button", { name: "Upgrade" }));

    expect(store.getState().modal.id).toBe("upgrade");
    expect(mockWindowOpen).not.toHaveBeenCalled();
    expect(window.name).toBe("");
  });

  it("links paid plans to the plain upgrade page", () => {
    const { mockWindowOpen } = setup({ hasPaidPlan: true });

    const href = new URL(
      screen.getByText("Upgrade link").getAttribute("href") ?? "",
    );
    expect(href.origin + href.pathname).toBe(`${STORE_ORIGIN}/upgrade`);
    expect(href.searchParams.has("email")).toBe(false);
    expect(
      screen.queryByRole("button", { name: "Upgrade" }),
    ).not.toBeInTheDocument();
    expect(mockWindowOpen).not.toHaveBeenCalled();
  });

  it("links non-admins to the upgrade page instead of opening the store", () => {
    const { mockWindowOpen } = setup({ isAdmin: false });

    const href = new URL(
      screen.getByText("Upgrade link").getAttribute("href") ?? "",
    );
    expect(href.origin + href.pathname).toBe(`${STORE_ORIGIN}/upgrade`);
    expect(href.searchParams.has("email")).toBe(false);
    expect(
      screen.queryByRole("button", { name: "Upgrade" }),
    ).not.toBeInTheDocument();
    expect(mockWindowOpen).not.toHaveBeenCalled();
  });

  it("does not check the token status on mount", () => {
    setup();

    expect(countRequests("GET", "token/status")).toBe(0);
  });

  it("opens the store with user details, UTM params and the return URL on self-hosted instances", async () => {
    const { mockWindowOpen } = setup();

    expect(screen.queryByText("Upgrade link")).not.toBeInTheDocument();
    await userEvent.click(screen.getByRole("button", { name: "Upgrade" }));

    expect(mockWindowOpen).toHaveBeenCalledTimes(1);
    expect(mockWindowOpen).toHaveBeenCalledWith(expect.any(String), "_blank");
    const url = new URL(mockWindowOpen.mock.lastCall?.[0] ?? "");
    expect(url.origin + url.pathname).toBe(
      `${STORE_ORIGIN}/checkout/upgrade/self-hosted`,
    );
    expect(Object.fromEntries(url.searchParams)).toEqual({
      email: "john.coltrane@example.com",
      first_name: "John",
      last_name: "Coltrane",
      company: "Basemeta",
      utm_source: "product",
      utm_medium: "upsell",
      utm_campaign: "branding",
      utm_content: "branding-upsell-admin-screen",
      source_plan: "oss",
      return_url: window.location.href,
    });
  });

  it("names the window only after a click and restores it on unmount", async () => {
    const { unmount } = setup();

    expect(window.name).toBe("");
    await userEvent.click(screen.getByRole("button", { name: "Upgrade" }));
    expect(window.name).toBe("metabase-instance");

    unmount();
    expect(window.name).toBe("");
  });

  it("leaves the window alone when the store tab is blocked", async () => {
    setup({ storeWindowOpens: false });

    await userEvent.click(screen.getByRole("button", { name: "Upgrade" }));
    sendTokenFromStore();
    await flushRequests();

    expect(window.name).toBe("");
    expect(countRequests("PUT")).toBe(0);
  });

  it("ignores store messages before a click", async () => {
    setup();

    sendTokenFromStore();
    await flushRequests();

    expect(countRequests("PUT")).toBe(0);
  });

  it.each([
    { name: "another origin", overrides: { origin: "https://evil.example" } },
    { name: "another source", overrides: { source: "someone-else" } },
    { name: "another message type", overrides: { type: "something-else" } },
  ])("ignores store messages from $name", async ({ overrides }) => {
    setup();

    await userEvent.click(screen.getByRole("button", { name: "Upgrade" }));
    sendMessage(overrides);
    await flushRequests();

    expect(countRequests("PUT")).toBe(0);
    expect(domUtils.reload).not.toHaveBeenCalled();
  });

  it("ignores store messages after unmount", async () => {
    const { unmount } = setup();

    await userEvent.click(screen.getByRole("button", { name: "Upgrade" }));
    unmount();
    sendTokenFromStore();
    await flushRequests();

    expect(countRequests("PUT")).toBe(0);
  });

  it("activates the token once when several CTAs were clicked", async () => {
    const { unmount } = setup({ labels: ["First", "Second"] });

    await userEvent.click(screen.getByRole("button", { name: "First" }));
    await userEvent.click(screen.getByRole("button", { name: "Second" }));
    sendTokenFromStore();

    await waitFor(() => {
      expect(domUtils.reload).toHaveBeenCalledTimes(1);
    });
    expect(countRequests("PUT", "premium-embedding-token")).toBe(1);

    unmount();
    expect(window.name).toBe("");
  });

  it("activates the token from the store, reports success back and reloads", async () => {
    const { mockPostMessage } = setup();

    await userEvent.click(screen.getByRole("button", { name: "Upgrade" }));
    sendTokenFromStore();

    await waitFor(() => {
      expect(domUtils.reload).toHaveBeenCalledTimes(1);
    });
    expect(countRequests("PUT", "premium-embedding-token")).toBe(1);
    expect(mockPostMessage).toHaveBeenCalledWith(
      {
        type: "license-token-activated",
        payload: { success: true },
        source: "metabase-instance",
      },
      STORE_ORIGIN,
    );
    expect(window.location.hash).toBe("#activated");
  });

  it("replaces an existing hash with the activation hash, keeping the path and query", async () => {
    window.history.replaceState(null, "", "/foo?bar=1#tab");
    const { mockWindowOpen } = setup();

    await userEvent.click(screen.getByRole("button", { name: "Upgrade" }));
    const storeUrl = new URL(mockWindowOpen.mock.lastCall?.[0] ?? "");
    expect(storeUrl.searchParams.get("return_url")).toBe(
      "http://localhost/foo?bar=1#tab",
    );

    sendTokenFromStore();
    await waitFor(() => {
      expect(domUtils.reload).toHaveBeenCalledTimes(1);
    });
    expect(window.location.href).toBe("http://localhost/foo?bar=1#activated");
  });

  it("shows the activation toast once after the reload", async () => {
    window.history.replaceState(null, "", "/#activated");
    setup({ labels: ["First", "Second"] });

    expect(
      await screen.findByText("License activated successfully"),
    ).toBeInTheDocument();
    expect(screen.getAllByText("License activated successfully")).toHaveLength(
      1,
    );
    expect(window.location.hash).toBe("");
  });

  it("shows an error and reports failure back when the token is invalid", async () => {
    const { mockPostMessage } = setup({ tokenActivation: false });

    await userEvent.click(screen.getByRole("button", { name: "Upgrade" }));
    sendTokenFromStore();

    await waitFor(() => {
      expect(mockPostMessage).toHaveBeenCalledWith(
        {
          type: "license-token-activated",
          payload: { success: false },
          source: "metabase-instance",
        },
        STORE_ORIGIN,
      );
    });
    expect(countRequests("PUT")).toBe(1);
    expect(
      await screen.findByText(
        "This token doesn't seem to be valid. Double-check it, then contact support if you think it should be working.",
      ),
    ).toBeInTheDocument();
    expect(domUtils.reload).not.toHaveBeenCalled();
  });

  it("shows a connectivity error and reports failure back when the token can't be validated", async () => {
    const { mockPostMessage } = setup({
      tokenActivation: false,
      tokenActivationStatus: 503,
    });

    await userEvent.click(screen.getByRole("button", { name: "Upgrade" }));
    sendTokenFromStore();

    expect(
      await screen.findByText(
        "We're having trouble validating your token. Please double-check that your instance can connect to Metabase's servers.",
      ),
    ).toBeInTheDocument();
    expect(mockPostMessage).toHaveBeenCalledWith(
      {
        type: "license-token-activated",
        payload: { success: false },
        source: "metabase-instance",
      },
      STORE_ORIGIN,
    );
    expect(countRequests("PUT")).toBe(1);
    expect(domUtils.reload).not.toHaveBeenCalled();
  });
});
