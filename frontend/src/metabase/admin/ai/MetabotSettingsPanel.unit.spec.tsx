import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupEnterpriseOnlyPlugin,
  setupEnterprisePlugins,
} from "__support__/enterprise";
import {
  findRequests,
  setupCollectionByIdEndpoint,
  setupCollectionsEndpoints,
  setupCustomVizPluginListEndpoint,
  setupPropertiesEndpoints,
  setupRecentViewsAndSelectionsEndpoints,
  setupRootCollectionItemsEndpoint,
  setupSettingsEndpoints,
  setupUpdateSettingEndpoint,
} from "__support__/server-mocks";
import {
  setupMetabotPromptSuggestionsEndpoint,
  setupMetabotsEndpoints,
} from "__support__/server-mocks/metabot";
import { mockSettings } from "__support__/settings";
import { createMockSettingsState } from "__support__/state";
import {
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
  waitFor,
  waitForLoaderToBeRemoved,
} from "__support__/ui";
import { waitForRequest } from "__support__/utils";
import { FIXED_METABOT_ENTITY_IDS } from "metabase/metabot/constants";
import { TEST_METABOT_IDS } from "metabase/metabot/tests/utils";
import { reinitialize } from "metabase/plugins";
import type {
  EnterpriseSettings,
  MetabotId,
  MetabotInfo,
  RecentItem,
  SettingDefinition,
} from "metabase-types/api";
import {
  createMockCollection,
  createMockMetabotInfo,
  createMockSettingDefinition,
  createMockSettings,
  createMockTokenFeatures,
} from "metabase-types/api/mocks";

import { MetabotSettingsPanel } from "./MetabotSettingsPanel";

const defaultMetabots = [
  createMockMetabotInfo({
    id: TEST_METABOT_IDS.INTERNAL,
    entity_id: FIXED_METABOT_ENTITY_IDS.DEFAULT,
  }),
  createMockMetabotInfo({
    id: TEST_METABOT_IDS.EMBEDDED,
    name: "Embedded Metabot",
    entity_id: FIXED_METABOT_ENTITY_IDS.EMBEDDED,
    collection_id: 21,
  }),
];

const defaultSeedCollections = [
  createMockCollection({ id: "root", name: "Our Analytics" }),
  {
    id: 21,
    name: "Collection Two",
    model: "collection",
    can_write: true,
    collection_name: "Collection Two Prime",
    parent_collection: {
      id: 3,
      name: "Collection Beta Prime",
    },
  },
  {
    id: 31,
    name: "Collection Three",
    model: "collection",
    can_write: true,
    parent_collection: {
      id: 3,
      name: "Collection Delta Prime",
    },
  },
  {
    id: 32,
    name: "Collection Four",
    model: "collection",
    can_write: true,
    parent_collection: {
      id: 3,
      name: "Collection Sigma Prime",
    },
  },
];
type SetupOpts = {
  metabotId?: MetabotId;
  metabots?: MetabotInfo[];
  seedCollections?: typeof defaultSeedCollections;
  settings?: EnterpriseSettings;
  settingDefinitions?: SettingDefinition[];
  hasContentVerificationFeature?: boolean;
  hasOfficialCollectionsFeature?: boolean;
  hasRemoteSyncFeature?: boolean;
  hasLibraryFeature?: boolean;
  hasEmbeddingFeature?: boolean;
};

const setup = async ({
  metabotId = TEST_METABOT_IDS.INTERNAL,
  metabots = defaultMetabots,
  seedCollections = defaultSeedCollections,
  settings = createMockSettings({ "llm-metabot-configured?": true }),
  settingDefinitions = [],
  hasContentVerificationFeature = false,
  hasOfficialCollectionsFeature = false,
  hasRemoteSyncFeature = false,
  hasLibraryFeature = false,
  hasEmbeddingFeature = false,
}: SetupOpts = {}) => {
  mockSettings({
    "token-features": createMockTokenFeatures({
      content_verification: hasContentVerificationFeature,
      official_collections: hasOfficialCollectionsFeature,
      remote_sync: hasRemoteSyncFeature,
      library: hasLibraryFeature,
      embedding_sdk: hasEmbeddingFeature,
    }),
  });
  if (hasEmbeddingFeature) {
    setupEnterprisePlugins();
    setupCustomVizPluginListEndpoint([]);
  }
  if (hasContentVerificationFeature) {
    setupEnterpriseOnlyPlugin("content_verification");
  }
  if (hasOfficialCollectionsFeature) {
    setupEnterpriseOnlyPlugin("official_collections");
  }
  if (hasRemoteSyncFeature) {
    setupEnterpriseOnlyPlugin("remote_sync");
  }
  if (hasLibraryFeature) {
    setupEnterpriseOnlyPlugin("library");
  }

  setupPropertiesEndpoints(settings);
  setupSettingsEndpoints(settingDefinitions);
  setupMetabotsEndpoints(metabots);
  setupCollectionByIdEndpoint({
    collections: seedCollections.map((c: any) => ({ id: c.model_id, ...c })),
  });
  setupRootCollectionItemsEndpoint({ rootCollectionItems: [] });
  setupCollectionsEndpoints({ collections: [] });

  // Unjustified type cast. FIXME
  setupRecentViewsAndSelectionsEndpoints(seedCollections as RecentItem[]);
  setupUpdateSettingEndpoint();

  metabots.forEach((mb) =>
    setupMetabotPromptSuggestionsEndpoint({
      metabotId: mb.id,
      prompts: [],
      paginationContext: {
        offset: 0,
        limit: 10,
        total: 0,
      },
    }),
  );

  const metabot = metabots.find((mb) => mb.id === metabotId) ?? metabots[0];

  const view = renderWithProviders(<MetabotSettingsPanel metabot={metabot} />, {
    storeInitialState: {
      settings: createMockSettingsState(settings),
    },
  });

  await waitFor(() => {
    expect(screen.getByTestId("metabot-enabled-toggle")).toBeEnabled();
  });

  return view;
};

const enabledToggle = () => screen.findByTestId("metabot-enabled-toggle");

const QUERY_EXECUTION_LABEL = "Let Metabot run queries and read their results";

const queryExecutionSwitch = () =>
  screen.findByRole("switch", { name: QUERY_EXECUTION_LABEL });

const setupQueryExecution = ({
  enabled = true,
  envName,
  metabotEnabled = true,
}: {
  enabled?: boolean;
  envName?: string;
  metabotEnabled?: boolean;
} = {}) =>
  setup({
    settings: createMockSettings({
      "llm-metabot-configured?": true,
      "metabot-enabled?": metabotEnabled,
      "metabot-query-execution-enabled?": enabled,
    }),
    settingDefinitions: [
      createMockSettingDefinition({
        key: "metabot-enabled?",
        value: metabotEnabled,
      }),
      createMockSettingDefinition({
        key: "metabot-query-execution-enabled?",
        value: envName ? undefined : enabled,
        is_env_setting: envName != null,
        env_name: envName,
      }),
    ],
  });

const getLastSettingUpdateCall = (settingKey: string) =>
  fetchMock.callHistory.lastCall(
    `path:/api/setting/${encodeURIComponent(settingKey)}`,
  );

describe("MetabotSettingsPanel", () => {
  mockGetBoundingClientRect();

  afterEach(() => {
    reinitialize();
  });

  it("should render the default metabot settings", async () => {
    await setup();
    expect(screen.getByText("Enable Metabot")).toBeInTheDocument();
  });

  it("should toggle default metabot enabled state", async () => {
    await setup();

    expect(await screen.findByText("Enable Metabot")).toBeInTheDocument();
    expect(
      await screen.findByText(/Metabot is Metabase's AI assistant/),
    ).toBeInTheDocument();
    expect(await screen.findByText("Metabot is enabled")).toBeInTheDocument();

    await userEvent.click(await enabledToggle());
    await waitForRequest(() => getLastSettingUpdateCall("metabot-enabled?"));
    const call = getLastSettingUpdateCall("metabot-enabled?");
    expect(call?.options?.body).toBe(JSON.stringify({ value: false }));
  });

  it("should show the default collection section title", async () => {
    await setup();
    expect(
      await screen.findByText(/Collection for natural language querying/),
    ).toBeInTheDocument();
  });

  it("should render a selected collection for embedded metabot", async () => {
    await setup({
      metabotId: TEST_METABOT_IDS.EMBEDDED,
      hasEmbeddingFeature: true,
    });
    expect(await screen.findByText("Collection Two")).toBeInTheDocument();
  });

  it("should render a root collection if collection_id is null for metabot", async () => {
    await setup({
      metabotId: TEST_METABOT_IDS.EMBEDDED,
      hasEmbeddingFeature: true,
      metabots: [
        createMockMetabotInfo({
          id: TEST_METABOT_IDS.EMBEDDED,
          name: "Embedded Metabot",
          entity_id: FIXED_METABOT_ENTITY_IDS.EMBEDDED,
          collection_id: null,
        }),
      ],
    });
    expect(await screen.findByText("Our Analytics")).toBeInTheDocument();
  });

  it("should change selected collection for embedded metabot", async () => {
    await setup({
      metabotId: TEST_METABOT_IDS.EMBEDDED,
      hasEmbeddingFeature: true,
    });

    expect(
      fetchMock.callHistory.calls(
        `path:/api/metabot/metabot/${TEST_METABOT_IDS.EMBEDDED}/prompt-suggestions?limit=10&offset=0`,
      ).length,
    ).toEqual(1); // should have loaded prompt suggestions

    expect(await screen.findByText("Collection Two")).toBeInTheDocument();
    await userEvent.click(screen.getByText("Pick a different collection"));

    await screen.findByText("Select a collection");
    await userEvent.click(await screen.findByText(/Recent items/));
    await waitForLoaderToBeRemoved();
    await userEvent.click(await screen.findByText(/Collection Three/));
    await userEvent.click(screen.getByRole("button", { name: "Select" }));

    await waitFor(async () => {
      const puts = await findRequests("PUT");
      expect(puts.length).toBe(1);
    });

    const puts = await findRequests("PUT");
    expect(puts[0].url).toMatch(
      new RegExp(`/api/metabot/metabot/${TEST_METABOT_IDS.EMBEDDED}`),
    );
    expect(puts[0].body).toEqual({ collection_id: 31 });
  });

  it("should show special copy for embedded metabot", async () => {
    await setup({
      metabotId: TEST_METABOT_IDS.EMBEDDED,
      hasEmbeddingFeature: true,
    });

    expect(
      await screen.findByText(/embedding the metabot component/i),
    ).toBeInTheDocument();
  });

  it("should toggle embedded metabot enabled state", async () => {
    await setup({
      metabotId: TEST_METABOT_IDS.EMBEDDED,
      hasEmbeddingFeature: true,
    });

    // Shows title but NOT description for embedded
    expect(
      await screen.findByText("Enable Embedded Metabot"),
    ).toBeInTheDocument();
    expect(
      screen.queryByText(/Metabot is Metabase's AI assistant/),
    ).not.toBeInTheDocument();

    // Toggle calls correct setting
    await userEvent.click(await enabledToggle());
    await waitForRequest(() =>
      getLastSettingUpdateCall("embedded-metabot-enabled?"),
    );
    const call = getLastSettingUpdateCall("embedded-metabot-enabled?");
    expect(call?.options?.body).toBe(JSON.stringify({ value: false }));
  });

  it("should not show verification switch without curation features", async () => {
    await setup();

    expect(
      screen.queryByText("Verified or curated content"),
    ).not.toBeInTheDocument();
    expect(
      screen.queryByText("Only use verified or curated content"),
    ).not.toBeInTheDocument();
  });

  it("should show verification switch with content_verification feature", async () => {
    await setup({ hasContentVerificationFeature: true });

    expect(
      await screen.findByText("Verified or curated content"),
    ).toBeInTheDocument();
    expect(
      await screen.findByText("Only use verified or curated content"),
    ).toBeInTheDocument();
    expect(
      await screen.findByRole("switch", {
        name: "Only use verified or curated content",
      }),
    ).toBeInTheDocument();
  });

  it("should show verification switch with only official_collections feature", async () => {
    await setup({ hasOfficialCollectionsFeature: true });

    expect(
      await screen.findByRole("switch", {
        name: "Only use verified or curated content",
      }),
    ).toBeInTheDocument();
  });

  it("should show verification switch with only remote_sync feature", async () => {
    await setup({ hasRemoteSyncFeature: true });

    expect(
      await screen.findByRole("switch", {
        name: "Only use verified or curated content",
      }),
    ).toBeInTheDocument();
  });

  it("should show verification switch with only library feature", async () => {
    await setup({ hasLibraryFeature: true });

    expect(
      await screen.findByRole("switch", {
        name: "Only use verified or curated content",
      }),
    ).toBeInTheDocument();
  });

  it("should allow enabling/disabling verified switch affecting use_verified_content", async () => {
    await setup({ hasContentVerificationFeature: true });

    const verifiedSwitch = await screen.findByRole("switch", {
      name: "Only use verified or curated content",
    });

    // Verify switch is initially unchecked (default metabot has use_verified_content: false)
    expect(verifiedSwitch).not.toBeChecked();

    // Click to enable
    await userEvent.click(verifiedSwitch);

    // Verify API call was made with correct payload
    await waitFor(async () => {
      const putRequests = await findRequests("PUT");
      expect(putRequests.length).toBe(1);
    });

    const putRequests = await findRequests("PUT");
    expect(putRequests[0].body).toEqual({ use_verified_content: true });
  });
});

describe("MetabotSettingsPanel query execution", () => {
  mockGetBoundingClientRect();

  afterEach(() => {
    reinitialize();
  });

  it.each([true, false])("shows the setting's value: %s", async (enabled) => {
    await setupQueryExecution({ enabled });

    expect(
      await screen.findByRole("switch", {
        name: QUERY_EXECUTION_LABEL,
        checked: enabled,
      }),
    ).toBeInTheDocument();
    expect(await queryExecutionSwitch()).toHaveAccessibleDescription(
      /The result rows are sent to your AI provider/,
    );
  });

  it("persists turning query execution off", async () => {
    await setupQueryExecution();

    await userEvent.click(await queryExecutionSwitch());
    await waitForRequest(() =>
      getLastSettingUpdateCall("metabot-query-execution-enabled?"),
    );
    const call = getLastSettingUpdateCall("metabot-query-execution-enabled?");
    expect(call?.options?.body).toBe(JSON.stringify({ value: false }));
  });

  it("locks query execution to the value an env var sets", async () => {
    await setupQueryExecution({
      envName: "MB_METABOT_QUERY_EXECUTION_ENABLED",
    });

    const toggle = await queryExecutionSwitch();
    expect(
      await screen.findByTestId("setting-env-var-message"),
    ).toHaveTextContent("MB_METABOT_QUERY_EXECUTION_ENABLED");
    expect(toggle).toBeChecked();
    expect(toggle).toBeDisabled();
    expect(toggle).toHaveAccessibleDescription(
      /set by the MB_METABOT_QUERY_EXECUTION_ENABLED environment variable/,
    );
  });

  it("hides query execution while Metabot is off", async () => {
    await setupQueryExecution({ metabotEnabled: false });

    expect(await screen.findByText("Metabot is disabled")).toBeInTheDocument();
    expect(
      screen.queryByRole("switch", { name: QUERY_EXECUTION_LABEL }),
    ).not.toBeInTheDocument();
  });

  it("doesn't show query execution for embedded Metabot", async () => {
    await setup({
      metabotId: TEST_METABOT_IDS.EMBEDDED,
      hasEmbeddingFeature: true,
    });

    expect(await screen.findByText("Collection Two")).toBeInTheDocument();
    expect(
      screen.queryByRole("switch", { name: QUERY_EXECUTION_LABEL }),
    ).not.toBeInTheDocument();
  });
});
