import { useState } from "react";

import { setupEnterpriseOnlyPlugin } from "__support__/enterprise";
import {
  setupCollectionByIdEndpoint,
  setupDatabasesEndpoints,
  setupRecentViewsAndSelectionsEndpoints,
  setupSearchEndpoints,
} from "__support__/server-mocks";
import { renderWithProviders, waitForLoaderToBeRemoved } from "__support__/ui";
import { ROOT_COLLECTION } from "metabase/common/collections/constants";
import * as Lib from "metabase-lib";
import { columnFinder } from "metabase-lib/test-helpers";
import type { Database, RecentItem, SearchResult } from "metabase-types/api";
import {
  createMockCollection,
  createMockModelResult,
} from "metabase-types/api/mocks";
import { createSampleDatabase } from "metabase-types/api/mocks/presets";

import { createMockNotebookStep } from "../../../test-utils";
import type { NotebookDataPickerOptions, NotebookStep } from "../../../types";
import { NotebookProvider } from "../../Notebook/context";
import { DataStep } from "../DataStep";

export interface SetupOpts {
  step?: NotebookStep;
  readOnly?: boolean;
  isEmbeddingSdk?: boolean;
  enterprisePlugins?: Parameters<typeof setupEnterpriseOnlyPlugin>[0][];
  searchItems?: SearchResult[];
  /** Filter search results by the `collection` and `include_dashboard_questions` params */
  filterSearchByScope?: boolean;
  /** Re-render the step with each query passed to `updateQuery` */
  applyQueryUpdates?: boolean;
  databases?: Database[];
  dataPickerOptions?: NotebookDataPickerOptions;
  recentItems?: RecentItem[];
}
export const setup = async ({
  step = createMockNotebookStep(),
  readOnly = false,
  isEmbeddingSdk = false,
  enterprisePlugins,
  searchItems = [],
  filterSearchByScope = false,
  applyQueryUpdates = false,
  databases = [createSampleDatabase()],
  dataPickerOptions,
  recentItems = [],
}: SetupOpts = {}) => {
  if (enterprisePlugins) {
    enterprisePlugins.forEach((plugin) => {
      setupEnterpriseOnlyPlugin(plugin);
    });
  }
  const mockWindowOpen = jest.spyOn(window, "open").mockImplementation();

  const updateQuery = jest.fn();
  setupCollectionByIdEndpoint({
    collections: [createMockCollection(ROOT_COLLECTION)],
  });
  setupDatabasesEndpoints(databases);
  setupRecentViewsAndSelectionsEndpoints(recentItems, ["selections"]);

  // In embedding SDK we call a different endpoint because we use a different data picker (metabase#52889)
  if (isEmbeddingSdk) {
    setupSearchEndpoints([
      createMockModelResult({
        id: 0,
        name: "Products",
      }),
    ]);
  } else {
    setupSearchEndpoints(searchItems, undefined, {
      filterByScope: filterSearchByScope,
    });
  }

  renderWithProviders(
    <NotebookProvider dataPickerOptions={dataPickerOptions}>
      <TestDataStep
        initialStep={step}
        readOnly={readOnly}
        applyQueryUpdates={applyQueryUpdates}
        updateQuery={updateQuery}
      />
    </NotebookProvider>,
  );

  await waitForLoaderToBeRemoved();

  const getNextQuery = (): Lib.Query => {
    const [lastCall] = updateQuery.mock.calls.slice(-1);
    return lastCall[0];
  };

  const getNextTableName = () => {
    const query = getNextQuery();
    const [sampleColumn] = Lib.visibleColumns(query, 0);
    return Lib.displayInfo(query, 0, sampleColumn).table?.displayName;
  };

  const getNextColumn = (columnName: string) => {
    const nextQuery = getNextQuery();
    const nextFields = Lib.fieldableColumns(nextQuery, 0);
    const findColumn = columnFinder(nextQuery, nextFields);
    const column = findColumn("ORDERS", columnName);
    return Lib.displayInfo(nextQuery, 0, column);
  };

  return { getNextQuery, getNextTableName, getNextColumn, mockWindowOpen };
};

function TestDataStep({
  initialStep,
  readOnly,
  applyQueryUpdates,
  updateQuery,
}: {
  initialStep: NotebookStep;
  readOnly: boolean;
  applyQueryUpdates: boolean;
  updateQuery: (query: Lib.Query) => void;
}) {
  const [step, setStep] = useState(initialStep);

  const handleUpdateQuery = async (query: Lib.Query) => {
    updateQuery(query);
    if (applyQueryUpdates) {
      setStep((step) => ({ ...step, query }));
    }
  };

  return (
    <DataStep
      step={step}
      query={step.query}
      stageIndex={step.stageIndex}
      readOnly={readOnly}
      color="background_surface-brand-strong"
      isLastOpened={false}
      reportTimezone="UTC"
      updateQuery={handleUpdateQuery}
    />
  );
}
