import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupHttpActionsEndpoints,
  setupPropertiesEndpoints,
  setupSettingsEndpoints,
  setupUpdateSettingEndpoint,
  setupUpdateSettingsEndpoint,
} from "__support__/server-mocks";
import { renderWithProviders, screen, waitFor } from "__support__/ui";
import { useListHttpActionsQuery } from "metabase/api";
import { useGetSetupGuideChecklistQuery } from "metabase/embedding/setup-guide/api/setup-guide";
import {
  createMockSettingDefinition,
  createMockSettings,
} from "metabase-types/api/mocks";

import { useAdminSetting, useAdminSettings } from "./use-admin-setting";

const TestComponent = () => {
  const { value, settingDetails, updateSetting, isLoading } =
    useAdminSetting("site-name");

  if (isLoading) {
    return <div>Loading...</div>;
  }

  return (
    <div>
      <div>{JSON.stringify({ value, settingDetails })}</div>
      <button
        onClick={async () => {
          await updateSetting({
            key: "site-name",
            value: "New Site Name",
          });
        }}
      >
        change site name
      </button>
    </div>
  );
};

// The setup guide checklist is derived from settings server-side, so a single
// setting write has to invalidate it -- otherwise the card stays stale until reload.
const TestChecklistComponent = () => {
  const { isLoading } = useGetSetupGuideChecklistQuery();
  const { updateSetting } = useAdminSetting("site-name");

  if (isLoading) {
    return <div>Loading...</div>;
  }

  return (
    <button
      onClick={() =>
        updateSetting({ key: "site-name", value: "New Site Name" })
      }
    >
      change site name
    </button>
  );
};

const TestHttpActionsComponent = () => {
  const { isLoading } = useListHttpActionsQuery();
  const { updateSetting } = useAdminSetting(
    "http-request-identity-allowed-origins",
  );

  if (isLoading) {
    return <div>Loading...</div>;
  }

  return (
    <button
      onClick={() =>
        updateSetting({
          key: "http-request-identity-allowed-origins",
          value: ["https://crm.acme.com"],
        })
      }
    >
      allow an origin
    </button>
  );
};

const TestMultipleSettingsComponent = () => {
  const { values, details, updateSettings, isLoading } = useAdminSettings([
    "site-name",
    "site-url",
  ] as const);

  if (isLoading) {
    return <div>Loading...</div>;
  }

  return (
    <div>
      <div data-testid="values">{JSON.stringify(values)}</div>
      <div data-testid="details">{JSON.stringify(details)}</div>
      <button
        onClick={async () => {
          await updateSettings({ "site-name": "Updated Site Name" });
        }}
      >
        change site name
      </button>
    </div>
  );
};

const setupMultipleSettings = async () => {
  setupPropertiesEndpoints(
    createMockSettings({
      "site-name": "Metabased",
      "site-url": "https://metabase.com",
    }),
  );
  setupSettingsEndpoints([
    createMockSettingDefinition({
      key: "site-name",
      is_env_setting: true,
      env_name: "MB_SPECIAL_SITE_NAME",
    }),
    createMockSettingDefinition({
      key: "site-url",
      is_env_setting: false,
    }),
  ]);
  setupUpdateSettingsEndpoint();
  renderWithProviders(<TestMultipleSettingsComponent />);
};

const setup = async () => {
  setupPropertiesEndpoints(createMockSettings({ "site-name": "Metabased" }));
  setupSettingsEndpoints([
    createMockSettingDefinition({
      key: "site-name",
      is_env_setting: true,
      env_name: "MB_SPECIAL_SITE_NAME",
    }),
  ]);
  setupUpdateSettingEndpoint();
  renderWithProviders(<TestComponent />);
};

describe("useAdminSetting", () => {
  it("should have loading state", async () => {
    await setup();
    expect(screen.getByText("Loading...")).toBeInTheDocument();
    await waitFor(async () => {
      expect(screen.queryByText("Loading...")).not.toBeInTheDocument();
    });
  });

  it("should get setting value", async () => {
    await setup();
    expect(await screen.findByText(/Metabased/)).toBeInTheDocument();
  });

  it("should get setting details", async () => {
    await setup();
    expect(
      await screen.findByText(/"is_env_setting":true/),
    ).toBeInTheDocument();
    expect(await screen.findByText(/MB_SPECIAL_SITE_NAME/)).toBeInTheDocument();
  });

  it("should allow setting mutation", async () => {
    await setup();
    const updateButton = await screen.findByText("change site name");

    // should update on refetch
    setupPropertiesEndpoints(
      createMockSettings({ "site-name": "New Site Name" }),
    );

    await userEvent.click(updateButton);

    await waitFor(() => {
      expect(screen.getByText(/New Site Name/)).toBeInTheDocument();
    });

    const apiCalls = fetchMock.callHistory.calls();
    const putCall = apiCalls.find((call) => call.request?.method === "PUT");

    expect(putCall?.request?.url).toContain("/api/setting/site-name");
  });
});

describe("setup guide checklist invalidation", () => {
  const CHECKLIST_URL = "path:/api/embedding-hub/checklist";

  const setupChecklist = async () => {
    fetchMock.get(CHECKLIST_URL, { checklist: {} });
    setupPropertiesEndpoints(createMockSettings({ "site-name": "Metabased" }));
    setupSettingsEndpoints([createMockSettingDefinition({ key: "site-name" })]);
    setupUpdateSettingEndpoint();
    renderWithProviders(<TestChecklistComponent />);
  };

  it("refetches the checklist after a single setting is written", async () => {
    await setupChecklist();
    const updateButton = await screen.findByText("change site name");
    expect(fetchMock.callHistory.calls(CHECKLIST_URL)).toHaveLength(1);

    await userEvent.click(updateButton);

    await waitFor(() => {
      expect(fetchMock.callHistory.calls(CHECKLIST_URL)).toHaveLength(2);
    });
  });
});

describe("HTTP action status invalidation", () => {
  it("refetches the HTTP actions after the identity origins are written", async () => {
    setupHttpActionsEndpoints([]);
    setupPropertiesEndpoints(createMockSettings());
    setupSettingsEndpoints([]);
    setupUpdateSettingEndpoint();
    renderWithProviders(<TestHttpActionsComponent />);
    const updateButton = await screen.findByText("allow an origin");
    const actionListCalls = () =>
      fetchMock.callHistory.calls("path:/api/action");
    // one request for each HTTP action type
    expect(actionListCalls()).toHaveLength(2);

    await userEvent.click(updateButton);

    await waitFor(() => expect(actionListCalls()).toHaveLength(4));
  });
});

describe("useAdminSettings", () => {
  it("should have loading state", async () => {
    await setupMultipleSettings();

    expect(screen.getByText("Loading...")).toBeInTheDocument();

    await waitFor(async () => {
      expect(screen.queryByText("Loading...")).not.toBeInTheDocument();
    });
  });

  it("should get multiple setting values", async () => {
    await setupMultipleSettings();

    const valuesElement = await screen.findByTestId("values");

    expect(valuesElement).toHaveTextContent(
      JSON.stringify({
        "site-name": "Metabased",
        "site-url": "https://metabase.com",
      }),
    );
  });

  it("should get multiple setting details", async () => {
    await setupMultipleSettings();

    const detailsElement = await screen.findByTestId("details");

    expect(detailsElement).toHaveTextContent(/site\-name/);
    expect(detailsElement).toHaveTextContent(/site\-url/);
    expect(detailsElement).toHaveTextContent(/MB_SPECIAL_SITE_NAME/);
  });

  it("should allow setting mutation", async () => {
    await setupMultipleSettings();
    const updateButton = await screen.findByText("change site name");

    await userEvent.click(updateButton);

    const apiCalls = fetchMock.callHistory.calls();
    const putCall = apiCalls.find((call) => call.request?.method === "PUT");
    expect(putCall?.request?.url).toMatch(/\/api\/setting/);
  });
});
