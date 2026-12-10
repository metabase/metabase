import { act } from "@testing-library/react";
import fetchMock from "fetch-mock";

import { setupSdkOutdatedReactHostsEndpoint } from "__support__/server-mocks";
import { renderWithProviders, screen, within } from "__support__/ui";
import type { SdkOutdatedReactHost } from "metabase-types/api";

import { SdkReactVersionAlert } from "./SdkReactVersionAlert";

interface SetupOpts {
  hosts: SdkOutdatedReactHost[];
}

function createHost(host: Partial<SdkOutdatedReactHost>): SdkOutdatedReactHost {
  return {
    id: 1,
    host: "app.example.com",
    created_at: "2026-10-01T10:00:00Z",
    last_seen_at: "2026-10-13T10:00:00Z",
    ...host,
  };
}

function setup({ hosts }: SetupOpts) {
  setupSdkOutdatedReactHostsEndpoint(hosts);
  renderWithProviders(<SdkReactVersionAlert />);
}

async function waitForRequests() {
  await act(async () => {
    await fetchMock.callHistory.flush(true);
    // RTK Query batches subscriber updates on a timer.
    await jest.runOnlyPendingTimersAsync();
  });
}

describe("SdkReactVersionAlert", () => {
  beforeEach(() => {
    jest.useFakeTimers();
  });

  afterEach(() => {
    jest.useRealTimers();
  });

  it("warns about React versions older than 19.2 and lists the host apps", async () => {
    setup({
      hosts: [
        createHost({ id: 3, host: "app.example.com" }),
        createHost({ id: 2, host: "admin.example.com" }),
        createHost({ id: 1, host: null }),
      ],
    });

    const alert = await screen.findByRole("alert");
    expect(alert).toHaveTextContent("Update host apps to React 19.2 or later");
    expect(within(alert).getByText("app.example.com")).toBeInTheDocument();
    expect(within(alert).getByText("admin.example.com")).toBeInTheDocument();
    expect(within(alert).getByText("Unknown host app")).toBeInTheDocument();
    expect(
      within(alert).getByRole("link", { name: "Learn more" }),
    ).toBeInTheDocument();
  });

  it("renders nothing when no host app uses a React version older than 19.2", async () => {
    setup({ hosts: [] });

    await waitForRequests();
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });
});
