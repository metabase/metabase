import userEvent from "@testing-library/user-event";

import {
  setupEnterpriseOnlyPlugin,
  setupEnterprisePlugins,
} from "__support__/enterprise";
import {
  setupDatabasesEndpoints,
  setupTokenStatusEndpoint,
} from "__support__/server-mocks";
import { setupPerformanceEndpoints } from "__support__/server-mocks/performance";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { createMockEntitiesState } from "__support__/store";
import {
  act,
  fireEvent,
  mockGetBoundingClientRect,
  renderWithProviders,
  screen,
} from "__support__/ui";
import { Route } from "metabase/router";
import type { CacheConfig, TokenFeatures } from "metabase-types/api";
import { CacheDurationUnit } from "metabase-types/api";
import {
  createMockCacheConfig,
  createMockCacheConfigWithDoNotCacheStrategy,
  createMockCacheConfigWithDurationStrategy,
  createMockCacheConfigWithMultiplierStrategy,
  createMockSettings,
  createMockTokenFeatures,
} from "metabase-types/api/mocks";
import { createSampleDatabase } from "metabase-types/api/mocks/presets";

import { StrategyEditorForDatabases } from "./StrategyEditorForDatabases";

export interface SetupOpts {
  enterprisePlugins?: Parameters<typeof setupEnterpriseOnlyPlugin>[0][] | "*";
  tokenFeatures?: Partial<TokenFeatures>;
  cacheConfigs?: CacheConfig[];
  databaseCount?: number;
  systemTimezone?: string;
}

const getDefaultCacheConfigs = (): CacheConfig[] => [
  createMockCacheConfigWithMultiplierStrategy({ model_id: 1 }),
  createMockCacheConfigWithDoNotCacheStrategy({ model_id: 2 }),
  createMockCacheConfigWithDurationStrategy({ model_id: 3 }),
  createMockCacheConfig({
    model: "root",
    model_id: 0,
    strategy: {
      type: "duration",
      duration: 1,
      unit: CacheDurationUnit.Hours,
      refresh_automatically: false,
    },
  }),
];

export const setupStrategyEditorForDatabases = ({
  enterprisePlugins,
  tokenFeatures = {},
  cacheConfigs = getDefaultCacheConfigs(),
  databaseCount = 4,
  systemTimezone,
}: SetupOpts = {}) => {
  // TreeTable is virtualized; without measured sizes jsdom would render no rows
  mockGetBoundingClientRect({ height: 800, width: 1000 });

  const storeInitialState = createMockState({
    entities: createMockEntitiesState({}),
    settings: mockSettings(
      createMockSettings({
        "token-features": createMockTokenFeatures(tokenFeatures),
        "system-timezone": systemTimezone,
      }),
    ),
  });

  if (enterprisePlugins) {
    if (enterprisePlugins === "*") {
      setupEnterprisePlugins();
    } else {
      enterprisePlugins.forEach(setupEnterpriseOnlyPlugin);
    }
  }
  setupTokenStatusEndpoint({ valid: !!enterprisePlugins });

  setupPerformanceEndpoints(cacheConfigs);

  const databases = Array.from({ length: databaseCount }, (_, i) =>
    createSampleDatabase({ id: i + 1, name: `Database ${i + 1}`, tables: [] }),
  );
  setupDatabasesEndpoints(databases);

  const TestStrategyEditorForDatabases = () => <StrategyEditorForDatabases />;

  return renderWithProviders(
    <Route path="*" element={<TestStrategyEditorForDatabases />} />,
    {
      storeInitialState,
      withRouter: true,
    },
  );
};

export const getSaveButton = async () =>
  await screen.findByTestId("strategy-form-submit-button");

/** The strategy picker is a Mantine Select; its options stack a bold title
 * over a description, so match `name` against the title prefix (e.g. `/^Duration/i`). */
export const selectCacheStrategy = async (name: RegExp) => {
  await userEvent.click(await screen.findByTestId("cache-strategy-select"));
  await userEvent.click(await screen.findByRole("option", { name }));
};

export const getCacheStrategySelect = () =>
  screen.getByTestId("cache-strategy-select");

export const changeInput = async (
  label: RegExp,
  expectedPlaceholder: number,
  value: number,
) => {
  const input = await screen.findByRole("spinbutton", {
    name: new RegExp(label),
  });
  expect(input).toHaveAttribute("placeholder", expectedPlaceholder.toString());
  act(() => {
    fireEvent.change(input, { target: { value } });
  });
  expect(input).toHaveValue(value);
};
