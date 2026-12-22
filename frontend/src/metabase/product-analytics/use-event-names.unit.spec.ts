import fetchMock from "fetch-mock";

import { createMockMetadata } from "__support__/metadata";
import { setupFieldValuesEndpoint } from "__support__/server-mocks";
import { renderHookWithProviders, waitFor } from "__support__/ui";
import { createMetadataProvider } from "metabase-lib/test-helpers";
import type {
  FieldValuesType,
  GetFieldValuesResponse,
} from "metabase-types/api";
import {
  PRODUCTS,
  PRODUCTS_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import { PRODUCTS_EVENT_TABLE, getTableQuery } from "./test-utils";
import { useEventNames } from "./use-event-names";

type SetupOpts = {
  hasFieldValues: FieldValuesType;
  values?: GetFieldValuesResponse["values"];
  hasMoreValues?: boolean;
};

const setup = ({
  hasFieldValues,
  values = [],
  hasMoreValues = false,
}: SetupOpts) => {
  setupFieldValuesEndpoint({
    field_id: PRODUCTS.CATEGORY,
    values,
    has_more_values: hasMoreValues,
  });
  const table = {
    ...PRODUCTS_EVENT_TABLE,
    fields: PRODUCTS_EVENT_TABLE.fields?.map((field) =>
      field.id === PRODUCTS.CATEGORY
        ? { ...field, has_field_values: hasFieldValues }
        : field,
    ),
  };
  const provider = createMetadataProvider({
    metadata: createMockMetadata({
      databases: [createSampleDatabase({ tables: [table] })],
    }),
  });
  const eventQuery = getTableQuery(provider, PRODUCTS_ID);
  return renderHookWithProviders(() => useEventNames(eventQuery, table), {});
};

describe("useEventNames", () => {
  it("has the column's cached values once they load", async () => {
    const { result } = setup({
      hasFieldValues: "list",
      values: [["log_in"]],
    });
    expect(result.current).toMatchObject({ names: [], isLoading: true });

    await waitFor(() =>
      expect(result.current).toMatchObject({
        names: [{ value: "log_in", label: "Log in" }],
        isLoading: false,
        shouldSearchOnServer: false,
      }),
    );
  });

  it("searches on the server when the cached values are cut off", async () => {
    const { result } = setup({
      hasFieldValues: "list",
      values: [["log_in"]],
      hasMoreValues: true,
    });

    await waitFor(() =>
      expect(result.current).toMatchObject({
        names: [{ value: "log_in", label: "Log in" }],
        shouldSearchOnServer: true,
      }),
    );
  });

  it.each<[string, FieldValuesType, boolean]>([
    ["searches on the server for", "search", true],
    ["has no names, and doesn't search, for", "none", false],
  ])(
    "%s a column whose values aren't cached",
    (_name, hasFieldValues, shouldSearchOnServer) => {
      const { result } = setup({ hasFieldValues });

      expect(result.current).toMatchObject({
        names: [],
        isLoading: false,
        shouldSearchOnServer,
      });
      expect(fetchMock.callHistory.calls()).toHaveLength(0);
    },
  );
});
