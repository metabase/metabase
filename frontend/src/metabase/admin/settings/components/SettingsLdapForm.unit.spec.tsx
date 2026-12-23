import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  findRequests,
  setupSettingsEndpoints,
  setupStatefulSettingsEndpoints,
} from "__support__/server-mocks";
import { createMockSettingsState, createMockState } from "__support__/state";
import {
  act,
  renderWithProviders,
  screen,
  waitFor,
  within,
} from "__support__/ui";
import { defer } from "metabase/utils/promise";
import type {
  EnterpriseSettingKey,
  EnterpriseSettings,
  SettingDefinition,
} from "metabase-types/api";
import { createMockGroup, createMockSettings } from "metabase-types/api/mocks";

import { SettingsLdapForm } from "./SettingsLdapForm";

const GROUPS = [
  createMockGroup(),
  createMockGroup({ id: 2, name: "Administrators", magic_group_type: "admin" }),
  createMockGroup({ id: 3, name: "foo", magic_group_type: null }),
  createMockGroup({ id: 4, name: "bar", magic_group_type: null }),
  createMockGroup({ id: 5, name: "flamingos", magic_group_type: null }),
  createMockGroup({ id: 6, name: "readonly", magic_group_type: null }),
];

const DEFAULT_USER_FILTER =
  "(&(objectClass=inetOrgPerson)(|(uid={login})(mail={login})))";

const DEFAULT_DEFINITIONS: SettingDefinition[] = [
  { key: "ldap-user-filter", default: DEFAULT_USER_FILTER },
  { key: "ldap-attribute-email", default: "mail" },
  { key: "ldap-attribute-firstname", default: "givenName" },
  { key: "ldap-attribute-lastname", default: "sn" },
];

const DEVS_DN = "cn=devs,ou=groups,dc=example,dc=org";
const OPS_DN = "cn=ops,ou=groups,dc=example,dc=org";
const RENAMED_DN = "cn=developers,ou=groups,dc=example,dc=org";
const LDAP_GROUP_PLACEHOLDER = "cn=people,ou=groups,dc=example,dc=org";

// the admin list only carries values that were set, so the test values stand in for those
const toDefinitions = (
  values: Partial<EnterpriseSettings>,
): SettingDefinition[] =>
  // Object.keys widens the keys of a typed record to string
  (Object.keys(values) as EnterpriseSettingKey[]).map((key) => ({
    key,
    value: values[key],
  }));

const setup = async ({
  settingValues = {},
  settingDefinitions = [],
  saveStatus,
  saveMessage,
}: {
  settingValues?: Partial<EnterpriseSettings>;
  // entries here win over the ones derived from settingValues
  settingDefinitions?: SettingDefinition[];
  saveStatus?: number;
  saveMessage?: string;
} = {}) => {
  const settings = createMockSettings(settingValues);
  delete settings["ldap-group-membership-filter"]; // not present in OSS
  const listedKeys = new Set(
    settingDefinitions.map((definition) => definition.key),
  );
  setupSettingsEndpoints([
    ...settingDefinitions,
    ...toDefinitions(settingValues).filter(({ key }) => !listedKeys.has(key)),
  ]);
  // the switch and the mappings read their values back after saving, so the properties mock has to remember writes
  const settingsStore = setupStatefulSettingsEndpoints(settings);
  if (saveStatus != null) {
    // a rejected write comes back as a plain-text reason, the way the settings endpoint reports a 400
    fetchMock.removeRoute("update-settings");
    fetchMock.put(
      "path:/api/setting",
      {
        status: saveStatus,
        body: saveMessage,
        headers: { "content-type": "text/plain" },
      },
      { name: "update-settings" },
    );
  }
  // a deleted group leaves the list, so the refetch after a deletion no longer offers it
  let groups = GROUPS;
  fetchMock.get("path:/api/permissions/group", () => groups);
  fetchMock.put("express:/api/permissions/membership/:id/clear", 204);
  fetchMock.delete("express:/api/permissions/group/:id", ({ url }) => {
    const groupId = Number(url.split("/").pop());
    groups = groups.filter(({ id }) => id !== groupId);
    return 204;
  });
  fetchMock.put(
    "path:/api/ldap/settings",
    { status: 204 },
    {
      name: "update-ldap-settings",
    },
  );

  renderWithProviders(<SettingsLdapForm />, {
    withUndos: true,
    storeInitialState: createMockState({
      settings: createMockSettingsState(settings),
    }),
  });

  await screen.findByText("Server settings");
  return { settingsStore };
};

const setupConfigured = (options: Parameters<typeof setup>[0] = {}) =>
  setup({
    ...options,
    settingValues: { "ldap-configured?": true, ...options.settingValues },
  });

const expandAttributes = async () => {
  await userEvent.click(screen.getByRole("button", { name: "Attributes" }));
};

const groupMappingSwitch = () =>
  screen.getByRole("switch", { name: "Group mapping" });

const findMappingRow = (name: string) =>
  screen
    .queryAllByTestId("group-mapping-row")
    .find((row) => within(row).queryByText(name) != null);

const clickWhenEnabled = async (element: HTMLElement) => {
  await waitFor(() => expect(element).toBeEnabled());
  await userEvent.click(element);
};

const addMapping = async (name: string, ...groupNames: string[]) => {
  await clickWhenEnabled(screen.getByRole("button", { name: "New" }));
  await userEvent.type(
    screen.getByPlaceholderText(LDAP_GROUP_PLACEHOLDER),
    name,
  );
  await userEvent.click(screen.getByPlaceholderText("Pick Metabase group..."));
  for (const groupName of groupNames) {
    await userEvent.click(
      await screen.findByRole("option", { name: groupName }),
    );
  }
  await userEvent.click(screen.getByRole("button", { name: "Add mapping" }));
};

const deleteMapping = async (
  name: string,
  cascadeLabel: RegExp,
  submitLabel: string,
) => {
  await clickWhenEnabled(
    within(findMappingRow(name)!).getByRole("button", {
      name: "Delete mapping",
    }),
  );
  const dialog = within(await screen.findByRole("dialog"));
  expect(dialog.getByText("Remove this group mapping?")).toBeInTheDocument();
  await userEvent.click(dialog.getByRole("radio", { name: cascadeLabel }));
  await userEvent.click(dialog.getByRole("button", { name: submitLabel }));
  await waitFor(() => expect(findMappingRow(name)).toBeUndefined());
};

describe("SettingsLdapForm", () => {
  const ATTRS = {
    "ldap-host": "example.com",
    "ldap-port": 123,
    "ldap-security": "ssl",
    "ldap-user-base": "user-base",
    "ldap-user-filter": "(filter1)",
    "ldap-bind-dn": "username",
    "ldap-password": "password",
    "ldap-attribute-email": "john@example.com",
    "ldap-attribute-firstname": "John",
    "ldap-attribute-lastname": "Doe",
    "ldap-enabled": true,
    "ldap-group-base": "group-base",
  } satisfies Partial<EnterpriseSettings>;

  it("should submit the correct payload", async () => {
    await setupConfigured({ settingValues: { "ldap-group-sync": true } });

    await userEvent.type(
      await screen.findByLabelText(/LDAP host/),
      ATTRS["ldap-host"],
    );

    const portInput = await screen.findByLabelText(/LDAP port/);
    await userEvent.clear(portInput);
    await userEvent.type(portInput, ATTRS["ldap-port"].toString());
    await userEvent.click(screen.getByRole("radio", { name: /SSL/ }));
    await userEvent.type(
      await screen.findByLabelText(/Username or DN/),
      ATTRS["ldap-bind-dn"],
    );
    await userEvent.type(
      screen.getByLabelText(/Password/),
      ATTRS["ldap-password"],
    );
    await userEvent.type(
      await screen.findByLabelText(/User search base/),
      ATTRS["ldap-user-base"],
    );
    await userEvent.type(
      await screen.findByLabelText(/User filter/),
      ATTRS["ldap-user-filter"],
    );
    await expandAttributes();
    await userEvent.type(
      await screen.findByLabelText(/Email attribute key/),
      ATTRS["ldap-attribute-email"],
    );
    await userEvent.type(
      await screen.findByLabelText(/First name attribute key/),
      ATTRS["ldap-attribute-firstname"],
    );
    await userEvent.type(
      await screen.findByLabelText(/Last name attribute key/),
      ATTRS["ldap-attribute-lastname"],
    );
    await userEvent.type(
      await screen.findByRole("textbox", { name: /Group search base/ }),
      ATTRS["ldap-group-base"],
    );

    await userEvent.click(await screen.findByRole("button", { name: /Save/ }));

    const [{ url, body }] = await findRequests("PUT");

    expect(url).toMatch(/api\/ldap\/settings/);
    expect(body).toEqual(ATTRS);
  });

  it("should hide the group membership filter on OSS", async () => {
    await setupConfigured({ settingValues: { "ldap-group-sync": true } });

    expect(
      screen.getByRole("textbox", { name: /Group search base/ }),
    ).toBeInTheDocument();
    expect(
      screen.queryByRole("textbox", { name: /Group membership filter/ }),
    ).not.toBeInTheDocument();
  });

  it("can remove a nullable field", async () => {
    await setupConfigured({ settingValues: ATTRS });

    await userEvent.clear(
      await screen.findByLabelText(/First name attribute key/),
    );
    await userEvent.click(await screen.findByRole("button", { name: /Save/ }));

    const [{ body }] = await findRequests("PUT");

    // if the field is omitted, this will be undefined instead of null
    expect(body["ldap-attribute-firstname"]).toBe(null);
    expect(body["ldap-attribute-lastname"]).toBe(
      ATTRS["ldap-attribute-lastname"],
    );
  });

  it("keeps the saved host when the settings refetch after a save fails", async () => {
    await setup({ settingValues: ATTRS });
    fetchMock.removeRoute("settings-list");
    fetchMock.get("path:/api/setting", 500, { name: "settings-list" });

    const hostInput = screen.getByLabelText(/LDAP host/);
    await userEvent.clear(hostInput);
    await userEvent.type(hostInput, "ldap.new.example.org");
    await userEvent.click(screen.getByRole("button", { name: /Save/ }));
    await waitFor(() =>
      expect(
        screen.getByRole("button", { name: /Success|Save/ }),
      ).toBeDisabled(),
    );

    const bindDnInput = screen.getByLabelText(/Username or DN/);
    await userEvent.clear(bindDnInput);
    await userEvent.type(bindDnInput, "cn=admin,dc=example,dc=org");
    await userEvent.click(screen.getByRole("button", { name: /Success|Save/ }));

    await waitFor(async () =>
      expect(await findRequests("PUT")).toHaveLength(2),
    );
    const [, { body }] = await findRequests("PUT");
    expect(body["ldap-host"]).toBe("ldap.new.example.org");
    expect(hostInput).toHaveValue("ldap.new.example.org");
  });

  it("does not offer user provisioning on OSS", async () => {
    await setup();

    expect(screen.queryByText("User provisioning")).not.toBeInTheDocument();
    expect(
      screen.queryByRole("switch", { name: "User provisioning" }),
    ).not.toBeInTheDocument();
  });

  it("lays the cards out in the designed order", async () => {
    await setup();

    const cardTitles = screen
      .getAllByRole("heading", { level: 2 })
      .map((heading) => heading.textContent);
    expect(cardTitles).toEqual([
      "Server settings",
      "User schema",
      "Attributes",
      "Group mapping",
    ]);
  });

  describe("defaults", () => {
    it("shows the defaults as placeholders and leaves unset fields empty", async () => {
      await setupConfigured({ settingDefinitions: DEFAULT_DEFINITIONS });

      const userFilter = screen.getByLabelText(/User filter/);
      expect(userFilter).toHaveValue("");
      expect(userFilter).toHaveAttribute("placeholder", DEFAULT_USER_FILTER);
      const port = screen.getByLabelText(/LDAP port/);
      expect(port).toHaveValue(null);
      expect(port).toHaveAttribute("placeholder", "389");

      await expandAttributes();

      expect(screen.getByLabelText(/Email attribute key/)).toHaveValue("");
      expect(screen.getByLabelText(/Email attribute key/)).toHaveAttribute(
        "placeholder",
        "mail",
      );
      expect(screen.getByLabelText(/First name attribute key/)).toHaveAttribute(
        "placeholder",
        "givenName",
      );
      expect(screen.getByLabelText(/Last name attribute key/)).toHaveAttribute(
        "placeholder",
        "sn",
      );
    });

    it("sends the default port when the field is left empty", async () => {
      await setup({ settingDefinitions: [{ key: "ldap-port", default: 636 }] });

      const port = screen.getByLabelText(/LDAP port/);
      expect(port).toHaveValue(null);
      expect(port).toHaveAttribute("placeholder", "636");
      await userEvent.type(screen.getByLabelText(/LDAP host/), "ldap.test");
      await userEvent.type(
        screen.getByLabelText(/User search base/),
        "ou=users,dc=example,dc=org",
      );
      await userEvent.click(screen.getByRole("button", { name: /Save/ }));

      const [{ body }] = await findRequests("PUT");
      expect(body["ldap-port"]).toBe(636);
    });

    it.each(["0", "99999"])(
      "rejects the out-of-range port %s",
      async (value) => {
        await setupConfigured();

        const port = screen.getByLabelText(/LDAP port/);
        await userEvent.clear(port);
        await userEvent.type(port, value);
        await userEvent.tab();

        expect(
          await screen.findByText(
            "Port must be a whole number between 1 and 65535",
          ),
        ).toBeInTheDocument();
        expect(screen.getByRole("button", { name: /Save/ })).toBeDisabled();
      },
    );

    it("rejects a port that is not a whole number, keeps the typed fields when the connection check fails, and saves a valid port (metabase#13313, metabase#16173, metabase#16226)", async () => {
      await setup();
      // the connection check only reaches the server on the right port, the way the backend reports a wrong one
      fetchMock.removeRoute("update-ldap-settings");
      fetchMock.put(
        "path:/api/ldap/settings",
        ({ options }) =>
          JSON.parse(String(options.body))["ldap-port"] === 389
            ? { status: 204 }
            : {
                status: 500,
                body: {
                  errors: {
                    "ldap-host": "Wrong host or port",
                    "ldap-port": "Wrong host or port",
                  },
                },
              },
        { name: "update-ldap-settings" },
      );
      const port = screen.getByLabelText(/LDAP port/);
      const typePort = async (value: string) => {
        await userEvent.clear(port);
        await userEvent.type(port, value);
        await userEvent.tab();
      };
      await userEvent.type(screen.getByLabelText(/LDAP host/), "localhost");
      await userEvent.type(
        screen.getByLabelText(/Username or DN/),
        "cn=admin,dc=example,dc=org",
      );
      await userEvent.type(screen.getByLabelText(/Password/), "adminpass");
      await userEvent.type(
        screen.getByLabelText(/User search base/),
        "ou=users,dc=example,dc=org",
      );

      await typePort("asd");
      expect(screen.queryByDisplayValue("asd")).not.toBeInTheDocument();
      expect(port).toHaveValue(null);

      await typePort("21.3");
      expect(
        await screen.findByText(
          "Port must be a whole number between 1 and 65535",
        ),
      ).toBeInTheDocument();

      await typePort("1");
      await userEvent.click(
        screen.getByRole("button", { name: "Save and enable" }),
      );
      expect(await screen.findAllByText("Wrong host or port")).toHaveLength(2);
      expect(screen.getByLabelText(/LDAP host/)).toHaveValue("localhost");
      expect(screen.getByLabelText(/User search base/)).toHaveValue(
        "ou=users,dc=example,dc=org",
      );
      expect(port).toHaveValue(1);

      await typePort("389 ");
      expect(
        screen.queryByText("Port must be a whole number between 1 and 65535"),
      ).not.toBeInTheDocument();
      await userEvent.click(
        screen.getByRole("button", { name: /Save and enable|Failed/ }),
      );
      expect(
        await screen.findByRole("button", { name: "Success" }),
      ).toBeInTheDocument();

      const puts = await findRequests("PUT");
      expect(puts.map(({ body }) => body["ldap-port"])).toEqual([1, 389]);
      expect(puts[1].body).toMatchObject({
        "ldap-host": "localhost",
        "ldap-bind-dn": "cn=admin,dc=example,dc=org",
        "ldap-password": "adminpass",
        "ldap-user-base": "ou=users,dc=example,dc=org",
        "ldap-enabled": true,
      });
      await act(() => fetchMock.callHistory.flush(true));
    });

    it("stays clean after typing the saved port back", async () => {
      await setup({ settingValues: { "ldap-port": 636 } });

      const port = screen.getByLabelText(/LDAP port/);
      await userEvent.type(port, "1");
      expect(screen.getByRole("button", { name: /Save/ })).toBeEnabled();
      await userEvent.type(port, "{Backspace}");

      expect(port).toHaveValue(636);
      expect(screen.getByRole("button", { name: /Save/ })).toBeDisabled();
    });

    it("shows the value an env var gives a field, read-only", async () => {
      await setup({
        settingValues: { "ldap-host": "ldap.env.test" },
        settingDefinitions: [
          { key: "ldap-host", is_env_setting: true, env_name: "MB_LDAP_HOST" },
        ],
      });

      const hostInput = screen.getByLabelText(/LDAP host/);
      expect(hostInput).toHaveValue("ldap.env.test");
      expect(hostInput).toHaveAttribute("readonly");
      expect(screen.getByText("Using MB_LDAP_HOST")).toBeInTheDocument();
    });

    it("says which env var locks the security setting", async () => {
      await setup({
        settingValues: { "ldap-security": "ssl" },
        settingDefinitions: [
          {
            key: "ldap-security",
            is_env_setting: true,
            env_name: "MB_LDAP_SECURITY",
          },
        ],
      });

      expect(screen.getByRole("radio", { name: "SSL" })).toBeChecked();
      expect(screen.getByText("Using MB_LDAP_SECURITY")).toBeInTheDocument();
    });

    it("shows no description under the security setting otherwise", async () => {
      await setup({
        settingDefinitions: [
          { key: "ldap-security", description: "Use SSL, TLS or plain text." },
        ],
      });

      expect(screen.getByRole("radio", { name: "None" })).toBeChecked();
      expect(
        screen.queryByText("Use SSL, TLS or plain text."),
      ).not.toBeInTheDocument();
    });

    it("keeps the attributes card disabled until LDAP is configured", async () => {
      await setup({ settingValues: { "ldap-attribute-email": "uid" } });

      const attributesHeader = screen.getByRole("button", {
        name: "Attributes",
      });
      expect(attributesHeader).toBeDisabled();
      expect(attributesHeader).toHaveAttribute("aria-expanded", "false");
    });

    it("keeps the attributes card collapsed until an attribute is customized", async () => {
      await setupConfigured({ settingDefinitions: DEFAULT_DEFINITIONS });

      expect(
        screen.getByRole("button", { name: "Attributes" }),
      ).toHaveAttribute("aria-expanded", "false");
      expect(screen.getByLabelText(/Email attribute key/)).not.toBeVisible();
    });

    it("opens the attributes card when an attribute is set", async () => {
      await setupConfigured({
        settingValues: { "ldap-attribute-email": "uid" },
      });

      expect(
        screen.getByRole("button", { name: "Attributes" }),
      ).toHaveAttribute("aria-expanded", "true");
      expect(screen.getByLabelText(/Email attribute key/)).toHaveValue("uid");
    });

    it("opens the attributes card when an attribute comes from an env var", async () => {
      await setupConfigured({
        settingDefinitions: [
          {
            key: "ldap-attribute-lastname",
            is_env_setting: true,
            env_name: "MB_LDAP_ATTRIBUTE_LASTNAME",
          },
        ],
      });

      expect(
        screen.getByRole("button", { name: "Attributes" }),
      ).toHaveAttribute("aria-expanded", "true");
      expect(
        screen.getByText("Using MB_LDAP_ATTRIBUTE_LASTNAME"),
      ).toBeInTheDocument();
    });
  });

  describe("group mapping", () => {
    it("stays disabled until LDAP is configured", async () => {
      await setup({ settingValues: { "ldap-group-sync": true } });

      expect(groupMappingSwitch()).toBeDisabled();
      expect(groupMappingSwitch()).toBeChecked();
      expect(
        screen.queryByText("Manual group mappings"),
      ).not.toBeInTheDocument();
      expect(
        screen.queryByRole("textbox", { name: /Group search base/ }),
      ).not.toBeInTheDocument();
    });

    it("turns group mapping on right away and reveals the mappings and the group fields", async () => {
      await setupConfigured();

      await userEvent.click(groupMappingSwitch());

      expect(groupMappingSwitch()).toBeChecked();
      expect(screen.getByText("Manual group mappings")).toBeInTheDocument();
      expect(screen.getByText("No mappings yet")).toBeInTheDocument();
      expect(
        screen.getByRole("textbox", { name: /Group search base/ }),
      ).toBeInTheDocument();
      expect(await screen.findByText("Changes saved")).toBeInTheDocument();
      const puts = await findRequests("PUT");
      expect(puts).toHaveLength(1);
      expect(puts[0].url).toMatch(/\/api\/setting\/ldap-group-sync$/);
      expect(puts[0].body).toEqual({ value: true });
      expect(screen.getByRole("button", { name: /Save/ })).toBeDisabled();
    });

    it("drops an unsaved group search base edit when group mapping is turned off", async () => {
      await setupConfigured({
        settingValues: {
          "ldap-group-sync": true,
          "ldap-group-base": "ou=groups,dc=example,dc=org",
        },
      });
      const saveButton = () => screen.getByRole("button", { name: /Save/ });
      const groupBase = () =>
        screen.getByRole("textbox", { name: /Group search base/ });

      await userEvent.type(groupBase(), "X");
      expect(saveButton()).toBeEnabled();

      await userEvent.click(groupMappingSwitch());
      await waitFor(() =>
        expect(groupMappingSwitch()).not.toHaveAttribute("aria-disabled"),
      );

      expect(saveButton()).toBeDisabled();
      await userEvent.click(groupMappingSwitch());
      await waitFor(() =>
        expect(groupMappingSwitch()).not.toHaveAttribute("aria-disabled"),
      );
      expect(groupBase()).toHaveValue("ou=groups,dc=example,dc=org");
    });

    it("leaves the hidden group fields out of a save while group mapping is off", async () => {
      await setupConfigured({
        settingValues: {
          "ldap-host": "ldap.example.org",
          "ldap-user-base": "ou=users,dc=example,dc=org",
          "ldap-group-base": "ou=groups,dc=example,dc=org",
          "ldap-group-sync": false,
        },
      });

      await userEvent.type(screen.getByLabelText(/LDAP host/), ".internal");
      await userEvent.click(screen.getByRole("button", { name: /Save/ }));

      const [{ body }] = await findRequests("PUT");
      expect(body["ldap-host"]).toBe("ldap.example.org.internal");
      expect(body).not.toHaveProperty("ldap-group-base");
    });

    it("leaves the save hint out while an env var holds group mapping", async () => {
      await setup({
        settingValues: { "ldap-group-sync": false },
        settingDefinitions: [
          {
            key: "ldap-group-sync",
            is_env_setting: true,
            env_name: "MB_LDAP_GROUP_SYNC",
          },
        ],
      });

      await waitFor(() =>
        expect(groupMappingSwitch()).toHaveAccessibleDescription(
          /Using MB_LDAP_GROUP_SYNC/,
        ),
      );
      expect(groupMappingSwitch()).not.toHaveAccessibleDescription(
        /Save the settings above to set up group mapping/,
      );
    });

    it("asks only for internal groups, since LDAP users are never tenants", async () => {
      await setupConfigured({ settingValues: { "ldap-group-sync": true } });

      await clickWhenEnabled(screen.getByRole("button", { name: "New" }));
      await userEvent.click(
        screen.getByPlaceholderText("Pick Metabase group..."),
      );
      expect(
        await screen.findByRole("option", { name: "bar" }),
      ).toBeInTheDocument();
      const groupRequests = (await findRequests("GET")).filter(({ url }) =>
        url.includes("/api/permissions/group"),
      );
      expect(groupRequests.length).toBeGreaterThan(0);
      expect(
        groupRequests.every(({ url }) => url.includes("tenancy=internal")),
      ).toBe(true);
    });

    it("adds a mapping and writes it without touching the page form", async () => {
      await setupConfigured({ settingValues: { "ldap-group-sync": true } });

      await clickWhenEnabled(screen.getByRole("button", { name: "New" }));
      expect(
        screen.queryByRole("button", { name: "New" }),
      ).not.toBeInTheDocument();
      await userEvent.type(
        screen.getByPlaceholderText(LDAP_GROUP_PLACEHOLDER),
        DEVS_DN,
      );
      await userEvent.click(
        screen.getByPlaceholderText("Pick Metabase group..."),
      );
      await userEvent.click(await screen.findByRole("option", { name: "bar" }));
      await userEvent.click(
        screen.getByRole("button", { name: "Add mapping" }),
      );

      expect(await screen.findByText("Mapping added")).toBeInTheDocument();
      const puts = await findRequests("PUT");
      expect(puts).toHaveLength(1);
      expect(puts[0].url).toMatch(/\/api\/setting$/);
      expect(puts[0].body).toEqual({
        "ldap-group-mappings": { [DEVS_DN]: [4] },
      });
      const row = findMappingRow(DEVS_DN);
      expect(row).toBeDefined();
      expect(within(row!).getByText("bar")).toBeInTheDocument();
      expect(screen.getByRole("button", { name: "New" })).toBeInTheDocument();
      expect(screen.getByRole("button", { name: /Save/ })).toBeDisabled();
    });

    it("keeps the row editor busy and open while the mapping write is in flight", async () => {
      const { settingsStore } = await setupConfigured({
        settingValues: { "ldap-group-sync": true },
      });
      // the properties mock holds the write until the test releases it, so the busy state can be seen
      const writeReleased = defer<void>();
      fetchMock.removeRoute("update-settings");
      fetchMock.put(
        "path:/api/setting",
        async ({ options }) => {
          await writeReleased.promise;
          Object.assign(settingsStore, JSON.parse(String(options.body)));
          return { status: 204 };
        },
        { name: "update-settings" },
      );

      await clickWhenEnabled(screen.getByRole("button", { name: "New" }));
      const nameInput = screen.getByPlaceholderText(LDAP_GROUP_PLACEHOLDER);
      await userEvent.type(nameInput, DEVS_DN);
      await userEvent.click(
        screen.getByPlaceholderText("Pick Metabase group..."),
      );
      await userEvent.click(await screen.findByRole("option", { name: "bar" }));
      // Enter keeps the focus in the field, so the Escape that follows reaches the editor
      await userEvent.click(nameInput);
      await userEvent.keyboard("{Enter}");

      const addButton = screen.getByRole("button", { name: "Add mapping" });
      expect(addButton).toHaveAttribute("data-loading", "true");
      expect(screen.getByRole("button", { name: "Cancel" })).toBeDisabled();
      await userEvent.keyboard("{Escape}");
      expect(nameInput).toBeInTheDocument();

      writeReleased.resolve();
      expect(await screen.findByText("Mapping added")).toBeInTheDocument();
      expect(findMappingRow(DEVS_DN)).toBeDefined();
      expect(screen.getByRole("button", { name: "New" })).toBeEnabled();
    });

    it("keeps the editor open and shows the backend's reason under the name", async () => {
      const reason = `qwf is not a valid DN. Example: ${LDAP_GROUP_PLACEHOLDER}`;
      await setupConfigured({
        settingValues: { "ldap-group-sync": true },
        saveStatus: 400,
        saveMessage: reason,
      });

      await addMapping("qwf", "bar");

      const nameInput = screen.getByPlaceholderText(LDAP_GROUP_PLACEHOLDER);
      expect(await screen.findByText(reason)).toBeInTheDocument();
      // the reason sits under the field, not in a toast as well
      expect(screen.getAllByText(reason)).toHaveLength(1);
      expect(nameInput).toBeInvalid();
      expect(nameInput).toHaveAccessibleErrorMessage(reason);
      expect(screen.getByRole("alert")).toHaveTextContent(reason);
      expect(nameInput).toHaveValue("qwf");
      expect(screen.getByRole("button", { name: "Add mapping" })).toBeEnabled();
      expect(screen.queryByTestId("group-mapping-row")).not.toBeInTheDocument();
      expect(screen.queryByText("Mapping added")).not.toBeInTheDocument();

      await userEvent.clear(nameInput);
      expect(screen.queryByText(reason)).not.toBeInTheDocument();
      expect(nameInput).not.toBeInvalid();
    });

    it("adds the mapping on Enter without submitting the page form", async () => {
      await setupConfigured({ settingValues: { "ldap-group-sync": true } });

      // a dirty page form has a live Save button, so Enter could submit it
      await userEvent.type(screen.getByLabelText(/LDAP host/), "ldap.test");
      expect(screen.getByRole("button", { name: /Save/ })).toBeEnabled();

      await clickWhenEnabled(screen.getByRole("button", { name: "New" }));
      const nameInput = screen.getByPlaceholderText(LDAP_GROUP_PLACEHOLDER);
      await userEvent.type(nameInput, DEVS_DN);
      await userEvent.click(
        screen.getByPlaceholderText("Pick Metabase group..."),
      );
      await userEvent.click(await screen.findByRole("option", { name: "bar" }));
      await userEvent.click(nameInput);
      await userEvent.keyboard("{Enter}");

      await waitFor(() => {
        expect(findMappingRow(DEVS_DN)).toBeDefined();
      });
      const puts = await findRequests("PUT");
      expect(puts).toHaveLength(1);
      expect(puts[0].url).toMatch(/\/api\/setting$/);
    });

    it("edits a mapping in place and rejects a name another mapping uses", async () => {
      await setupConfigured({
        settingValues: {
          "ldap-group-sync": true,
          "ldap-group-mappings": { [DEVS_DN]: [3], [OPS_DN]: [4] },
        },
      });

      await clickWhenEnabled(
        within(findMappingRow(DEVS_DN)!).getByRole("button", {
          name: "Edit mapping",
        }),
      );
      const nameInput = screen.getByLabelText("LDAP group name");
      expect(nameInput).toHaveValue(DEVS_DN);
      expect(screen.getByText("foo")).toBeInTheDocument();
      await userEvent.clear(nameInput);
      await userEvent.type(nameInput, OPS_DN);
      expect(
        screen.getByText("A mapping for this group already exists"),
      ).toBeInTheDocument();
      expect(screen.getByRole("button", { name: "Save" })).toBeDisabled();
      await userEvent.clear(nameInput);
      await userEvent.type(nameInput, RENAMED_DN);
      await userEvent.click(screen.getByLabelText("Metabase groups"));
      await userEvent.click(await screen.findByRole("option", { name: "bar" }));
      await userEvent.click(screen.getByRole("button", { name: "Save" }));

      expect(await screen.findByText("Mapping updated")).toBeInTheDocument();
      const [{ body }] = await findRequests("PUT");
      expect(body).toEqual({
        "ldap-group-mappings": { [RENAMED_DN]: [3, 4], [OPS_DN]: [4] },
      });
      const names = screen
        .getAllByTestId("group-mapping-row")
        .map((row) => within(row).getAllByText(/./)[0].textContent);
      expect(names).toEqual([RENAMED_DN, OPS_DN]);
    });

    it("deletes a mapping and clears its groups after the mapping is gone", async () => {
      await setupConfigured({
        settingValues: {
          "ldap-group-sync": true,
          "ldap-group-mappings": { [DEVS_DN]: [4], [OPS_DN]: [3] },
        },
      });

      await clickWhenEnabled(
        within(findMappingRow(DEVS_DN)!).getByRole("button", {
          name: "Delete mapping",
        }),
      );
      await userEvent.click(
        await screen.findByRole("radio", { name: /Also remove all members/ }),
      );
      await userEvent.click(
        screen.getByRole("button", { name: "Remove mapping and members" }),
      );

      expect(await screen.findByText("Mapping deleted")).toBeInTheDocument();
      const puts = await findRequests("PUT");
      const mappingsWrite = puts.findIndex(({ url }) =>
        /\/api\/setting$/.test(url),
      );
      const clearWrite = puts.findIndex(({ url }) =>
        url.includes("/api/permissions/membership/4/clear"),
      );
      expect(puts[mappingsWrite].body).toEqual({
        "ldap-group-mappings": { [OPS_DN]: [3] },
      });
      expect(clearWrite).toBeGreaterThan(mappingsWrite);
      expect(
        puts.some(({ url }) =>
          url.includes("/api/permissions/membership/3/clear"),
        ),
      ).toBe(false);
      await waitFor(() => expect(findMappingRow(DEVS_DN)).toBeUndefined());
    });

    it("deletes or clears the groups of mappings, drops deleted groups from the other mappings and never touches Administrators", async () => {
      await setupConfigured({ settingValues: { "ldap-group-sync": true } });

      await addMapping("cn=People1", "Administrators", "foo", "bar");
      await waitFor(() =>
        expect(findMappingRow("cn=People1")).toHaveTextContent(
          "Administrators, foo, bar",
        ),
      );
      await addMapping("cn=People2", "foo", "flamingos");
      await waitFor(() =>
        expect(findMappingRow("cn=People2")).toHaveTextContent(
          "foo, flamingos",
        ),
      );
      await addMapping("cn=People3", "flamingos", "readonly");
      await waitFor(() =>
        expect(findMappingRow("cn=People3")).toHaveTextContent(
          "flamingos, readonly",
        ),
      );

      await deleteMapping(
        "cn=People2",
        /delete the groups/i,
        "Remove mapping and delete groups",
      );
      expect(await screen.findByText("Mapping deleted")).toBeInTheDocument();
      await act(() => fetchMock.callHistory.flush(true));
      const deletes = await findRequests("DELETE");
      expect(deletes.map(({ url }) => new URL(url).pathname)).toEqual([
        "/api/permissions/group/3",
        "/api/permissions/group/5",
      ]);
      await waitFor(() =>
        expect(findMappingRow("cn=People1")).toHaveTextContent(
          "Administrators, bar",
        ),
      );
      expect(findMappingRow("cn=People3")).toHaveTextContent("readonly");
      expect(findMappingRow("cn=People3")).not.toHaveTextContent("flamingos");

      await clickWhenEnabled(screen.getByRole("button", { name: "New" }));
      await userEvent.click(
        screen.getByPlaceholderText("Pick Metabase group..."),
      );
      // the list refetches after the deletion, so the deleted groups leave it once that lands
      await waitFor(() => {
        const listbox = screen.getByRole("listbox");
        expect(
          within(listbox).queryByRole("option", { name: "foo" }),
        ).not.toBeInTheDocument();
        expect(
          within(listbox).queryByRole("option", { name: "flamingos" }),
        ).not.toBeInTheDocument();
      });
      expect(
        within(screen.getByRole("listbox")).getByRole("option", {
          name: "readonly",
        }),
      ).toBeInTheDocument();
      await userEvent.click(screen.getByRole("button", { name: "Cancel" }));

      await deleteMapping(
        "cn=People3",
        /remove all members/i,
        "Remove mapping and members",
      );
      await deleteMapping(
        "cn=People1",
        /remove all members/i,
        "Remove mapping and members",
      );
      await waitFor(async () =>
        expect(
          (await findRequests("PUT")).filter(({ url }) =>
            url.includes("/clear"),
          ),
        ).toHaveLength(2),
      );
      await act(() => fetchMock.callHistory.flush(true));

      const puts = await findRequests("PUT");
      expect(
        puts
          .filter(({ url }) => url.includes("/clear"))
          .map(({ url }) => new URL(url).pathname),
      ).toEqual([
        "/api/permissions/membership/6/clear",
        "/api/permissions/membership/4/clear",
      ]);
      expect(
        puts
          .filter(({ url }) => new URL(url).pathname === "/api/setting")
          .map(({ body }) => body["ldap-group-mappings"]),
      ).toEqual([
        { "cn=People1": [2, 3, 4] },
        { "cn=People1": [2, 3, 4], "cn=People2": [3, 5] },
        { "cn=People1": [2, 3, 4], "cn=People2": [3, 5], "cn=People3": [5, 6] },
        { "cn=People1": [2, 3, 4], "cn=People3": [5, 6] },
        { "cn=People1": [2, 4], "cn=People3": [6] },
        { "cn=People1": [2, 4] },
        {},
      ]);
      expect(groupMappingSwitch()).toBeChecked();
      expect(screen.getByText("No mappings yet")).toBeInTheDocument();
      await act(() => fetchMock.callHistory.flush(true));
    });
  });
});
