import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupHttpActionsEndpoints,
  setupHttpRequestItemsEndpoints,
  setupSettingsEndpoints,
  setupStatefulSettingsEndpoints,
  setupUpdateSettingEndpoint,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import { reinitialize } from "metabase/plugins";
import { Route } from "metabase/router";
import { useListHttpActionsQuery } from "metabase-enterprise/api";
import type {
  EnterpriseSettings,
  HttpRequestEnv,
  HttpRequestSecret,
  SettingDefinition,
} from "metabase-types/api";
import {
  createMockHttpRequestEnv,
  createMockHttpRequestSecret,
  createMockSettingDefinition,
  createMockSettings,
  createMockTokenFeatures,
  createMockUser,
  createMockUserInfo,
} from "metabase-types/api/mocks";

import { HttpRequestEnvListPage } from "../../pages/HttpRequestEnvListPage";
import { HttpRequestSecretListPage } from "../../pages/HttpRequestSecretListPage";

const CRM_API_TOKEN = createMockHttpRequestSecret({
  id: 1,
  name: "crm_api_token",
  allowed_hosts: ["https://crm.acme.com"],
  used_by: [
    { id: 1, name: "requestDiscount" },
    { id: 3, name: "lookupDeal" },
  ],
  creator: createMockUserInfo({ common_name: "Ann Admin" }),
});

const SLACK_BOT_TOKEN: HttpRequestSecret = {
  name: "slack_bot_token",
  set: false,
  used_by: [{ id: 2, name: "fileBugReport" }],
};

const CRM_BASE_URL = createMockHttpRequestEnv({
  id: 1,
  name: "crm_base_url",
  value: "https://crm.acme.com",
  used_by: [{ id: 3, name: "lookupDeal" }],
});

// the actions' template supplies a default, which applies while the variable isn't set
const SLACK_API_URL: HttpRequestEnv = {
  name: "slack_api_url",
  set: false,
  used_by: [
    { id: 2, name: "postUpdate", default: "https://slack.com/api" },
    { id: 6, name: "replyInThread", default: "https://slack.com/api" },
  ],
};

// an HTTP request that reads the variable itself has no default to fall back to
const SHARED_API_URL: HttpRequestEnv = {
  name: "shared_api_url",
  set: false,
  used_by: [
    { id: 7, name: "postDigest", default: "https://slack.com/api" },
    { id: 8, name: "lookupChannel" },
  ],
};

const ERP_URL: HttpRequestEnv = {
  name: "erp_url",
  set: false,
  used_by: [{ id: 5, name: "syncOrders" }],
};

const SECRET_VALUE = "s3cr3t-value";

type JwtSharedSecret = "none" | "stored" | "env";

// /api/setting masks a stored secret and leaves out one set by an env var
const JWT_SHARED_SECRET_DEFINITIONS: Record<
  JwtSharedSecret,
  SettingDefinition<"jwt-shared-secret">
> = {
  none: createMockSettingDefinition({ key: "jwt-shared-secret", value: null }),
  stored: createMockSettingDefinition({
    key: "jwt-shared-secret",
    value: "**********ab",
  }),
  env: createMockSettingDefinition({
    key: "jwt-shared-secret",
    value: null,
    is_env_setting: true,
    env_name: "MB_JWT_SHARED_SECRET",
  }),
};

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
  page?: "secrets" | "variables";
  secrets?: HttpRequestSecret[];
  envs?: HttpRequestEnv[];
  jwtSharedSecret?: JwtSharedSecret;
  identityOrigins?: string[];
  areIdentityOriginsFromEnv?: boolean;
  isRemoteSyncReadOnly?: boolean;
  hasHttpActionList?: boolean;
};

function setup({
  page = "secrets",
  secrets = [CRM_API_TOKEN, SLACK_BOT_TOKEN],
  envs = [CRM_BASE_URL, SLACK_API_URL, SHARED_API_URL, ERP_URL],
  jwtSharedSecret = "none",
  identityOrigins = [],
  areIdentityOriginsFromEnv = false,
  isRemoteSyncReadOnly = false,
  hasHttpActionList = false,
}: SetupOpts = {}) {
  const settings: Partial<EnterpriseSettings> = {
    // JWT login also needs the identity provider URI, which signing the identity doesn't
    "jwt-configured": false,
    "http-request-identity-allowed-origins": identityOrigins,
    "remote-sync-enabled": isRemoteSyncReadOnly,
    "remote-sync-type": isRemoteSyncReadOnly ? "read-only" : undefined,
    "token-features": createMockTokenFeatures({
      sso_jwt: true,
      remote_sync: isRemoteSyncReadOnly,
    }),
  };
  setupHttpRequestItemsEndpoints("secret", secrets);
  setupHttpRequestItemsEndpoints("env", envs);
  setupStatefulSettingsEndpoints(createMockSettings(settings));
  setupSettingsEndpoints([
    JWT_SHARED_SECRET_DEFINITIONS[jwtSharedSecret],
    ...(areIdentityOriginsFromEnv ? [IDENTITY_ORIGINS_ENV_DEFINITION] : []),
  ]);
  if (isRemoteSyncReadOnly) {
    setupEnterpriseOnlyPlugin("remote_sync");
  }
  if (hasHttpActionList) {
    setupHttpActionsEndpoints([]);
  }
  const state = createMockState({
    currentUser: createMockUser({ is_superuser: true }),
    settings: mockSettings(settings),
  });

  renderWithProviders(
    <Route
      path="/"
      element={
        <>
          {page === "secrets" ? (
            <HttpRequestSecretListPage />
          ) : (
            <HttpRequestEnvListPage />
          )}
          {hasHttpActionList && <HttpActionList />}
        </>
      }
    />,
    { withRouter: true, storeInitialState: state },
  );
}

const findRow = (name: string) =>
  screen.findByRole("row", { name: new RegExp(name) });

async function openRowMenuItem(name: string, item: RegExp) {
  const row = await findRow(name);
  await userEvent.click(
    within(row).getByRole("button", { name: `${name} options` }),
  );
  await userEvent.click(screen.getByRole("menuitem", { name: item }));
}

/** Opens a new secret with a name and an origin, and no value. */
async function openNewSecret() {
  await userEvent.click(
    await screen.findByRole("button", { name: /New secret/ }),
  );
  const dialog = await screen.findByRole("dialog", { name: "Create secret" });
  await userEvent.type(within(dialog).getByLabelText("Name"), "erp_token");
  await userEvent.type(
    within(dialog).getByLabelText("Allowed origins"),
    "erp.acme.com",
  );
  return dialog;
}

async function getLastRequestBody(name: string) {
  await waitFor(() => expect(fetchMock.callHistory.called(name)).toBe(true));
  const body: unknown = await fetchMock.callHistory
    .lastCall(name)
    ?.request?.json();
  return body;
}

const PAGES = [
  {
    page: "secrets",
    stored: CRM_API_TOKEN,
    columns: ["Name", "Allowed origins", "Status", "Used by", "Created by"],
    storedCells: ["https://crm.acme.com", "Set", "2 actions", "Ann Admin"],
    usedByLabel: "2 actions",
    usedBy: [
      { name: "requestDiscount", href: "/data-studio/http-actions/1" },
      { name: "lookupDeal", href: "/data-studio/http-actions/3" },
    ],
    unset: SLACK_BOT_TOKEN,
    createDialog: "Create secret",
    fillCreate: async (dialog: HTMLElement) => {
      // saved as typed, spaces included
      await userEvent.type(within(dialog).getByLabelText("Value"), " xoxb-1 ");
      await userEvent.type(
        within(dialog).getByLabelText("Allowed origins"),
        "https://slack.com",
      );
    },
    createRoute: "http-request-secret-post",
    createBody: {
      name: "slack_bot_token",
      value: " xoxb-1 ",
      allowed_hosts: ["https://slack.com"],
    },
    caseClashMessage:
      "A secret named crm_api_token is set, but names must match exactly, case included. Rename that secret to CRM_API_TOKEN, or change the actions that use CRM_API_TOKEN to use crm_api_token.",
    deleteRoute: "http-request-secret-1-delete",
  },
  {
    page: "variables",
    stored: CRM_BASE_URL,
    columns: ["Name", "Value", "Status", "Used by"],
    storedCells: [
      "https://crm.acme.com",
      "Use it as {{env.crm_base_url}}",
      "Set",
      "1 action",
    ],
    usedByLabel: "1 action",
    usedBy: [{ name: "lookupDeal", href: "/data-studio/http-actions/3" }],
    unset: ERP_URL,
    createDialog: "Create variable",
    fillCreate: async (dialog: HTMLElement) => {
      await userEvent.type(
        within(dialog).getByLabelText("Value"),
        "https://erp.acme.com",
      );
    },
    createRoute: "http-request-env-post",
    createBody: { name: "erp_url", value: "https://erp.acme.com" },
    caseClashMessage:
      "A variable named crm_base_url is set, but names must match exactly, case included. Rename that variable to CRM_BASE_URL, or change the actions that use CRM_BASE_URL to use crm_base_url.",
    deleteRoute: "http-request-env-1-delete",
  },
] as const;

describe("HttpRequestValueList", () => {
  beforeEach(() => {
    mockGetBoundingClientRect({ width: 1000, height: 1000 });
  });

  afterEach(() => {
    reinitialize();
  });

  describe.each(PAGES)("the $page page", (kind) => {
    it("shows each stored value's columns", async () => {
      setup({ page: kind.page });

      const row = await findRow(kind.stored.name);
      expect(
        screen
          .getAllByRole("columnheader")
          .map((header) => header.textContent)
          .filter(Boolean),
      ).toEqual(kind.columns);
      kind.storedCells.forEach((text) =>
        expect(within(row).getByText(text)).toBeInTheDocument(),
      );
    });

    it("links to each action that uses a value on hovering its action count", async () => {
      setup({ page: kind.page });

      const row = await findRow(kind.stored.name);
      await userEvent.hover(within(row).getByText(kind.usedByLabel));

      const list = await screen.findByRole("list", { name: "Used by" });
      kind.usedBy.forEach(({ name, href }) =>
        expect(within(list).getByRole("link", { name })).toHaveAttribute(
          "href",
          href,
        ),
      );
    });

    it("lists a name that actions use and this instance hasn't set as Not set, with Set value", async () => {
      setup({ page: kind.page });

      const row = await findRow(kind.unset.name);
      expect(within(row).getByText("Not set")).toBeInTheDocument();
      expect(within(row).getByText("1 action")).toBeInTheDocument();

      await userEvent.click(
        within(row).getByRole("button", { name: "Set value" }),
      );
      const dialog = await screen.findByRole("dialog", {
        name: kind.createDialog,
      });
      expect(within(dialog).getByLabelText("Name")).toHaveValue(
        kind.unset.name,
      );
      await kind.fillCreate(dialog);
      await userEvent.click(
        within(dialog).getByRole("button", { name: "Create" }),
      );

      expect(await getLastRequestBody(kind.createRoute)).toEqual(
        kind.createBody,
      );
    });

    it("hints that names are matched exactly when a set value's name differs only in case, and offers no Set value", async () => {
      const name = kind.stored.name.toUpperCase();
      const used_by = [{ id: 4, name: "syncDeals" }];
      setup({
        page: kind.page,
        secrets: [CRM_API_TOKEN, { name, set: false, used_by }],
        envs: [CRM_BASE_URL, { name, set: false, used_by }],
      });

      const row = await findRow(name);
      expect(within(row).getByText(kind.caseClashMessage)).toBeInTheDocument();
      // names are unique ignoring case, so the backend refuses to create this one
      expect(
        within(row).queryByRole("button", { name: "Set value" }),
      ).not.toBeInTheDocument();
    });

    it("deletes a value after a confirmation that lists the actions that use it", async () => {
      setup({ page: kind.page });

      await openRowMenuItem(kind.stored.name, /Delete/);
      const dialog = await screen.findByRole("dialog", {
        name: `Delete ${kind.stored.name}?`,
      });
      expect(
        within(dialog).getByText(
          "These actions use it and will see it as not set:",
        ),
      ).toBeInTheDocument();
      kind.usedBy.forEach(({ name }) =>
        expect(within(dialog).getByText(name)).toBeInTheDocument(),
      );

      await userEvent.click(
        within(dialog).getByRole("button", { name: "Delete" }),
      );

      await waitFor(() =>
        expect(fetchMock.callHistory.called(kind.deleteRoute)).toBe(true),
      );
    });
  });

  describe("secrets", () => {
    it("keeps the stored value when the origins don't change and the value is left empty", async () => {
      setup();

      await openRowMenuItem("crm_api_token", /Edit/);
      const dialog = await screen.findByRole("dialog", { name: "Edit secret" });
      expect(within(dialog).getByLabelText("Allowed origins")).toHaveValue(
        "https://crm.acme.com",
      );
      await userEvent.type(within(dialog).getByLabelText("Name"), "_v2");
      await userEvent.click(
        within(dialog).getByRole("button", { name: "Save" }),
      );

      expect(await getLastRequestBody("http-request-secret-1-put")).toEqual({
        name: "crm_api_token_v2",
        allowed_hosts: ["https://crm.acme.com"],
      });
    });

    it("asks for the value again when the allowed origins change, and says why", async () => {
      setup();

      await openRowMenuItem("crm_api_token", /Edit/);
      const dialog = await screen.findByRole("dialog", { name: "Edit secret" });
      await userEvent.type(
        within(dialog).getByLabelText("Allowed origins"),
        "{enter}https://api.acme.com",
      );

      expect(
        await within(dialog).findByText(
          "Changing the allowed origins needs the value again, so that nobody who doesn't know it can send it to another origin.",
        ),
      ).toBeInTheDocument();
      expect(
        within(dialog).getByRole("button", { name: "Save" }),
      ).toBeDisabled();

      await userEvent.type(
        within(dialog).getByLabelText("Value"),
        SECRET_VALUE,
      );
      await userEvent.click(
        within(dialog).getByRole("button", { name: "Save" }),
      );

      expect(await getLastRequestBody("http-request-secret-1-put")).toEqual({
        name: "crm_api_token",
        value: SECRET_VALUE,
        allowed_hosts: ["https://crm.acme.com", "https://api.acme.com"],
      });
    });

    it("doesn't ask for the value when the origins only change in case or order", async () => {
      setup({
        secrets: [
          {
            ...CRM_API_TOKEN,
            allowed_hosts: ["https://crm.acme.com", "https://api.acme.com"],
          },
        ],
      });

      await openRowMenuItem("crm_api_token", /Edit/);
      const dialog = await screen.findByRole("dialog", { name: "Edit secret" });
      const origins = within(dialog).getByLabelText("Allowed origins");
      await userEvent.clear(origins);
      await userEvent.type(
        origins,
        "https://API.acme.com{enter}https://crm.acme.com",
      );
      await userEvent.click(
        within(dialog).getByRole("button", { name: "Save" }),
      );

      expect(await getLastRequestBody("http-request-secret-1-put")).toEqual({
        name: "crm_api_token",
        allowed_hosts: ["https://API.acme.com", "https://crm.acme.com"],
      });
    });

    it("never shows a secret's value after it's saved", async () => {
      setup();

      await openRowMenuItem("crm_api_token", /Edit/);
      let dialog = await screen.findByRole("dialog", { name: "Edit secret" });
      await userEvent.type(
        within(dialog).getByLabelText("Value"),
        SECRET_VALUE,
      );
      await userEvent.click(
        within(dialog).getByRole("button", { name: "Save" }),
      );
      await waitFor(() =>
        expect(screen.queryByRole("dialog")).not.toBeInTheDocument(),
      );

      expect(screen.queryByDisplayValue(SECRET_VALUE)).not.toBeInTheDocument();
      expect(document.body).not.toHaveTextContent(SECRET_VALUE);

      await openRowMenuItem("crm_api_token", /Edit/);
      dialog = await screen.findByRole("dialog", { name: "Edit secret" });
      const value = within(dialog).getByLabelText("Value");
      expect(value).toHaveValue("");
      expect(value).toHaveAttribute("type", "password");
      expect(value).toHaveAttribute(
        "placeholder",
        "Leave empty to keep the current value",
      );
    });

    it("refuses a value that is only whitespace", async () => {
      setup();

      const dialog = await openNewSecret();
      await userEvent.type(within(dialog).getByLabelText("Value"), "   ");

      expect(
        await within(dialog).findByRole("button", { name: "Create" }),
      ).toBeDisabled();
    });

    it("shows an origin the backend refuses on the origins field", async () => {
      const message = "The origins a secret may be sent to, at least one.";
      setup();
      fetchMock.modifyRoute("http-request-secret-post", {
        response: { status: 400, body: { errors: { allowed_hosts: message } } },
      });

      const dialog = await openNewSecret();
      await userEvent.type(
        within(dialog).getByLabelText("Value"),
        SECRET_VALUE,
      );
      await userEvent.click(
        within(dialog).getByRole("button", { name: "Create" }),
      );

      expect(await within(dialog).findByText(message)).toBeInTheDocument();
      expect(within(dialog).getByLabelText("Allowed origins")).toHaveAttribute(
        "aria-invalid",
        "true",
      );
    });

    it("shows the backend's refusal to change the origins without the value under the form, since it names no field", async () => {
      const message =
        "Changing the allowed hosts of a secret requires its value.";
      setup();
      fetchMock.modifyRoute("http-request-secret-1-put", {
        response: { status: 400, body: message },
      });

      await openRowMenuItem("crm_api_token", /Edit/);
      const dialog = await screen.findByRole("dialog", { name: "Edit secret" });
      await userEvent.click(
        within(dialog).getByRole("button", { name: "Save" }),
      );

      expect(await within(dialog).findByRole("alert")).toHaveTextContent(
        message,
      );
    });

    it("keeps secrets and identity editable under a read-only remote sync, since this instance sets them", async () => {
      setup({ isRemoteSyncReadOnly: true });

      const row = await findRow("crm_api_token");
      expect(screen.queryByText("Managed in git")).not.toBeInTheDocument();
      expect(screen.getByRole("button", { name: /New secret/ })).toBeEnabled();
      expect(
        within(row).getByRole("button", { name: "crm_api_token options" }),
      ).toBeEnabled();
      const panel = screen.getByRole("region", { name: "Identity" });
      expect(
        within(panel).getByLabelText("Origins that receive the identity"),
      ).toBeEnabled();
    });
  });

  describe("identity", () => {
    it("says that the JWT SSO secret isn't set, links to its settings and warns whom to trust", async () => {
      setup({ jwtSharedSecret: "none" });

      const panel = await screen.findByRole("region", { name: "Identity" });
      expect(
        await within(panel).findByText(
          "The JWT SSO secret isn't set, so no action can send the user's identity.",
        ),
      ).toBeInTheDocument();
      expect(
        within(panel).getByRole("link", { name: "JWT SSO settings" }),
      ).toHaveAttribute("href", "/admin/settings/authentication/jwt");
      expect(
        within(panel).getByText(
          /Any service that holds the JWT SSO secret can create Metabase logins for anyone, admins included./,
        ),
      ).toBeInTheDocument();
    });

    it.each<JwtSharedSecret>(["stored", "env"])(
      "says that a JWT SSO secret set as %s is set, which is all that signing the identity needs",
      async (jwtSharedSecret) => {
        setup({ jwtSharedSecret });

        const panel = await screen.findByRole("region", { name: "Identity" });
        expect(
          await within(panel).findByText("The JWT SSO secret is set."),
        ).toBeInTheDocument();
      },
    );

    it("saves no origin once the field is cleared", async () => {
      setup({ identityOrigins: ["https://crm.acme.com"] });

      const panel = await screen.findByRole("region", { name: "Identity" });
      await userEvent.clear(
        within(panel).getByLabelText("Origins that receive the identity"),
      );
      await userEvent.click(
        within(panel).getByRole("button", { name: "Save" }),
      );

      const path = "path:/api/setting/http-request-identity-allowed-origins";
      await waitFor(() =>
        expect(
          fetchMock.callHistory.calls(path, { method: "PUT" }),
        ).toHaveLength(1),
      );
      const [call] = fetchMock.callHistory.calls(path, { method: "PUT" });
      expect(JSON.parse(String(call.options.body))).toEqual({ value: [] });
    });

    it("shows an origin the backend refuses on the origins field", async () => {
      const message =
        'Invalid origin: "crm.acme.com". Expected scheme://host[:port] with scheme http or https.';
      setup();
      setupUpdateSettingEndpoint({ status: 400, body: message });

      const panel = await screen.findByRole("region", { name: "Identity" });
      const origins = within(panel).getByLabelText(
        "Origins that receive the identity",
      );
      await userEvent.type(origins, "crm.acme.com");
      await userEvent.click(
        within(panel).getByRole("button", { name: "Save" }),
      );

      expect(await within(panel).findByText(message)).toBeInTheDocument();
      expect(origins).toHaveAttribute("aria-invalid", "true");
    });

    it("shows origins that an environment variable sets, read-only and with no save", async () => {
      setup({
        identityOrigins: ["https://crm.acme.com"],
        areIdentityOriginsFromEnv: true,
      });

      const panel = await screen.findByRole("region", { name: "Identity" });
      expect(
        await within(panel).findByText(
          /MB_HTTP_REQUEST_IDENTITY_ALLOWED_ORIGINS/,
        ),
      ).toBeInTheDocument();
      const origins = within(panel).getByLabelText(
        "Origins that receive the identity",
      );
      expect(origins).toHaveValue("https://crm.acme.com");
      expect(origins).toHaveAttribute("readonly");
      expect(
        within(panel).queryByRole("button", { name: "Save" }),
      ).not.toBeInTheDocument();
    });

    it("saves the origins allowed to receive the identity, one per line", async () => {
      setup({ identityOrigins: ["https://crm.acme.com"] });

      const panel = await screen.findByRole("region", { name: "Identity" });
      const origins = within(panel).getByLabelText(
        "Origins that receive the identity",
      );
      expect(origins).toHaveValue("https://crm.acme.com");
      await userEvent.type(origins, "{enter} https://api.acme.com {enter}");
      await userEvent.click(
        within(panel).getByRole("button", { name: "Save" }),
      );

      const path = "path:/api/setting/http-request-identity-allowed-origins";
      await waitFor(() =>
        expect(
          fetchMock.callHistory.calls(path, { method: "PUT" }),
        ).toHaveLength(1),
      );
      const [call] = fetchMock.callHistory.calls(path, { method: "PUT" });
      expect(JSON.parse(String(call.options.body))).toEqual({
        value: ["https://crm.acme.com", "https://api.acme.com"],
      });
    });

    it("refetches the HTTP actions after the origins are saved, since their status depends on them", async () => {
      setup({ hasHttpActionList: true });
      const actionListCalls = () =>
        fetchMock.callHistory.calls("path:/api/action");
      // one request for each HTTP action type
      await waitFor(() => expect(actionListCalls()).toHaveLength(2));

      const panel = await screen.findByRole("region", { name: "Identity" });
      await userEvent.type(
        within(panel).getByLabelText("Origins that receive the identity"),
        "https://crm.acme.com",
      );
      await userEvent.click(
        within(panel).getByRole("button", { name: "Save" }),
      );

      await waitFor(() => expect(actionListCalls()).toHaveLength(4));
    });
  });

  describe("variables", () => {
    it("shows whether each variable is set, falls back to the default every action using it has, or isn't set", async () => {
      setup({ page: "variables" });

      const setRow = await findRow("crm_base_url");
      expect(within(setRow).getByText("Set")).toBeInTheDocument();

      const defaultRow = await findRow("slack_api_url");
      expect(
        within(defaultRow).getByText("Default in use"),
      ).toBeInTheDocument();
      expect(
        within(defaultRow).getByText("Default: slack.com/api"),
      ).toBeInTheDocument();
      expect(within(defaultRow).queryByText("Not set")).not.toBeInTheDocument();
      expect(
        within(defaultRow).getByRole("button", { name: "Set value" }),
      ).toBeInTheDocument();

      // an action that uses it has no default to fall back to
      const partialRow = await findRow("shared_api_url");
      expect(within(partialRow).getByText("Not set")).toBeInTheDocument();
      expect(within(partialRow).queryByText(/Default/)).not.toBeInTheDocument();

      expect(
        within(await findRow("erp_url")).getAllByText("Not set"),
      ).toHaveLength(1);
    });

    it("edits a variable's value", async () => {
      setup({ page: "variables" });

      await openRowMenuItem("crm_base_url", /Edit/);
      const dialog = await screen.findByRole("dialog", {
        name: "Edit variable",
      });
      const value = within(dialog).getByLabelText("Value");
      expect(value).toHaveValue("https://crm.acme.com");
      await userEvent.clear(value);
      await userEvent.type(value, "https://crm.example.com");
      await userEvent.click(
        within(dialog).getByRole("button", { name: "Save" }),
      );

      expect(await getLastRequestBody("http-request-env-1-put")).toEqual({
        name: "crm_base_url",
        value: "https://crm.example.com",
      });
    });
  });
});
