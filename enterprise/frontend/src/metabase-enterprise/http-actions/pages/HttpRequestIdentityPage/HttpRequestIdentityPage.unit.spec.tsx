import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  getRouteRequests,
  setupHttpActionsEndpoints,
  setupSettingsEndpoints,
  setupStatefulSettingsEndpoints,
  setupUpdateSettingEndpoint,
} from "__support__/server-mocks";
import { mockRemoteSyncSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen, waitFor, within } from "__support__/ui";
import { reinitialize } from "metabase/plugins";
import { Route } from "metabase/router";
import * as Urls from "metabase/urls";
import { useListHttpActionsQuery } from "metabase-enterprise/api";
import {
  createMockSettingDefinition,
  createMockTokenFeatures,
  createMockUser,
} from "metabase-types/api/mocks";

import { clickButton } from "../HttpActionPage/tests/setup";

import { HttpRequestIdentityPage } from "./HttpRequestIdentityPage";

const JWT_SHARED_SECRET_DEFINITION = createMockSettingDefinition({
  key: "jwt-shared-secret",
  value: null,
});

const IDENTITY_ORIGINS_ENV_DEFINITION = createMockSettingDefinition({
  key: "http-request-identity-allowed-origins",
  is_env_setting: true,
  env_name: "MB_HTTP_REQUEST_IDENTITY_ALLOWED_ORIGINS",
});

/** Keeps the HTTP action list loaded, as another page that shows it would. */
function HttpActionList() {
  useListHttpActionsQuery();
  return null;
}

type SetupOpts = {
  identityOrigins?: string[];
  areIdentityOriginsFromEnv?: boolean;
  isRemoteSyncReadOnly?: boolean;
  hasHttpActionList?: boolean;
};

function setup({
  identityOrigins = [],
  areIdentityOriginsFromEnv = false,
  isRemoteSyncReadOnly = false,
  hasHttpActionList = false,
}: SetupOpts = {}) {
  const settings = mockRemoteSyncSettings(isRemoteSyncReadOnly, {
    // JWT login also needs the identity provider URI, which signing the identity doesn't
    "jwt-configured": false,
    "http-request-identity-allowed-origins": identityOrigins,
    "token-features": createMockTokenFeatures({ sso_jwt: true }),
  });
  setupStatefulSettingsEndpoints(settings.values);
  setupSettingsEndpoints([
    JWT_SHARED_SECRET_DEFINITION,
    ...(areIdentityOriginsFromEnv ? [IDENTITY_ORIGINS_ENV_DEFINITION] : []),
  ]);
  if (hasHttpActionList) {
    setupHttpActionsEndpoints([]);
  }
  const state = createMockState({
    currentUser: createMockUser({ is_superuser: true }),
    settings,
  });

  renderWithProviders(
    <Route
      path={Urls.dataStudioHttpActionIdentity()}
      element={
        <>
          <HttpRequestIdentityPage />
          {hasHttpActionList && <HttpActionList />}
        </>
      }
    />,
    {
      withRouter: true,
      initialRoute: Urls.dataStudioHttpActionIdentity(),
      storeInitialState: state,
    },
  );
}

async function findIdentityPanel() {
  const panel = await screen.findByRole("region", { name: "Identity" });
  const origins = within(panel).getByLabelText(
    "Origins that receive the identity",
  );
  return { panel, origins };
}

function getPageHeader() {
  return screen.getByTestId("data-actions-header");
}

describe("HttpRequestIdentityPage", () => {
  afterEach(() => {
    reinitialize();
  });

  it("shows the origins that receive the identity", async () => {
    setup({ identityOrigins: ["https://crm.acme.com"] });

    const { origins } = await findIdentityPanel();
    expect(origins).toHaveValue("https://crm.acme.com");
  });

  it("keeps the identity editable under a read-only remote sync, since this instance sets it", async () => {
    setup({ isRemoteSyncReadOnly: true });

    const { origins } = await findIdentityPanel();
    expect(origins).toBeEnabled();
  });

  it("links to the JWT SSO settings", async () => {
    setup();

    const panel = await screen.findByRole("region", { name: "Identity" });
    expect(
      within(panel).getByRole("link", { name: "JWT SSO settings" }),
    ).toHaveAttribute("href", "/admin/settings/authentication/jwt");
  });

  it.each([
    { edit: (origins: HTMLElement) => userEvent.clear(origins), saved: [] },
    {
      edit: (origins: HTMLElement) =>
        userEvent.type(origins, "{enter} https://api.acme.com {enter}"),
      saved: ["https://crm.acme.com", "https://api.acme.com"],
    },
  ])(
    "saves the origins allowed to receive the identity, one per line: $saved",
    async ({ edit, saved }) => {
      setup({ identityOrigins: ["https://crm.acme.com"] });

      const { origins } = await findIdentityPanel();
      expect(origins).toHaveValue("https://crm.acme.com");
      await edit(origins);
      await clickButton(getPageHeader(), "Save");

      await waitFor(() =>
        expect(getRouteRequests("update-setting")).toEqual([
          {
            pathname: "/api/setting/http-request-identity-allowed-origins",
            body: { value: saved },
          },
        ]),
      );
      await waitFor(() =>
        expect(
          within(getPageHeader()).queryByRole("button", { name: "Save" }),
        ).not.toBeInTheDocument(),
      );
    },
  );

  it("offers Cancel and Save once the origins change, and Cancel puts back the saved origins", async () => {
    setup({ identityOrigins: ["https://crm.acme.com"] });

    const { origins } = await findIdentityPanel();
    const header = getPageHeader();
    expect(
      within(header).queryByRole("button", { name: "Save" }),
    ).not.toBeInTheDocument();

    await userEvent.type(origins, "{enter}https://api.acme.com");
    expect(within(header).getByRole("button", { name: "Save" })).toBeEnabled();

    await clickButton(header, "Cancel");
    expect(origins).toHaveValue("https://crm.acme.com");
    expect(
      within(header).queryByRole("button", { name: "Cancel" }),
    ).not.toBeInTheDocument();
    expect(getRouteRequests("update-setting")).toEqual([]);
  });

  it("asks before leaving the page with origins that aren't saved", async () => {
    setup();

    const { origins } = await findIdentityPanel();
    await userEvent.type(origins, "https://api.acme.com");
    await userEvent.click(screen.getByRole("tab", { name: "Actions" }));

    expect(
      await screen.findByText("Discard your changes?"),
    ).toBeInTheDocument();
  });

  it("shows an origin the backend refuses on the origins field", async () => {
    const message =
      'Invalid origin: "crm.acme.com". Expected scheme://host[:port] with scheme http or https.';
    setup();
    setupUpdateSettingEndpoint({ status: 400, body: message });

    const { panel, origins } = await findIdentityPanel();
    await userEvent.type(origins, "crm.acme.com");
    await clickButton(getPageHeader(), "Save");

    expect(await within(panel).findByText(message)).toBeInTheDocument();
    expect(origins).toHaveAttribute("aria-invalid", "true");
  });

  it("shows origins that an environment variable sets, read-only and with no save", async () => {
    setup({
      identityOrigins: ["https://crm.acme.com"],
      areIdentityOriginsFromEnv: true,
    });

    const { origins } = await findIdentityPanel();
    expect(origins).toHaveValue("https://crm.acme.com");
    await waitFor(() => expect(origins).toHaveAttribute("readonly"));
    expect(
      screen.queryByRole("button", { name: "Save" }),
    ).not.toBeInTheDocument();
  });

  it("refetches the HTTP actions after the origins are saved, since their status depends on them", async () => {
    setup({ hasHttpActionList: true });
    const actionListCalls = () =>
      fetchMock.callHistory.calls("path:/api/action");
    await waitFor(() => expect(actionListCalls()).toHaveLength(1));

    const { origins } = await findIdentityPanel();
    await userEvent.type(origins, "https://crm.acme.com");
    await clickButton(getPageHeader(), "Save");

    await waitFor(() => expect(actionListCalls()).toHaveLength(2));
  });
});
