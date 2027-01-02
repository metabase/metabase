import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import { setupEnginesEndpoint } from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen } from "__support__/ui";
import type { FormLocation } from "metabase/databases/types";
import type {
  DatabaseData,
  Engine,
  EngineKey,
  Settings,
} from "metabase-types/api";

import { DatabaseForm } from "../DatabaseForm";

import { TEST_ENGINES } from "./engines.mock";

export interface SetupOpts {
  settings?: Settings;
  enterprisePlugins?: Parameters<typeof setupEnterpriseOnlyPlugin>[0][];
  engines?: Record<string, Engine>;
  initialValues?: Partial<DatabaseData> & { engine?: EngineKey };
  isAdvanced?: boolean;
  location?: FormLocation;
}

export const setup = async ({
  settings,
  enterprisePlugins,
  engines = TEST_ENGINES,
  initialValues = {},
  isAdvanced = true,
  location = "admin",
}: SetupOpts = {}) => {
  setupEnginesEndpoint(engines);

  const state = createMockState({
    settings: mockSettings({ ...settings }),
  });

  if (enterprisePlugins) {
    enterprisePlugins.forEach((plugin) => {
      setupEnterpriseOnlyPlugin(plugin);
    });
  }

  const onSubmit = jest.fn();

  renderWithProviders(
    <DatabaseForm
      initialValues={{
        engine: "h2",
        ...initialValues,
      }}
      config={{ isAdvanced }}
      onSubmit={onSubmit}
      location={location}
    />,
    {
      storeInitialState: state,
    },
  );

  await screen.findByTestId("database-form");

  return { onSubmit };
};
