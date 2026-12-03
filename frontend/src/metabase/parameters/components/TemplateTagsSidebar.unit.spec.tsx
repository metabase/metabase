import userEvent from "@testing-library/user-event";
import { Suspense, startTransition, useState } from "react";

import {
  createMockMetadata,
  createMockMetadataFromState,
} from "__support__/metadata";
import {
  setupDatabasesEndpoints,
  setupParameterValuesEndpoints,
  setupSearchEndpoints,
} from "__support__/server-mocks";
import { createMockState } from "__support__/state";
import { createMockEntitiesState } from "__support__/store";
import { renderWithProviders, screen } from "__support__/ui";
import { defer } from "metabase/utils/promise";
import * as Lib from "metabase-lib";
import { createMetadataProvider } from "metabase-lib/test-helpers";
import Question from "metabase-lib/v1/Question";
import type { RowValue } from "metabase-types/api";
import { createMockCard, createMockDatabase } from "metabase-types/api/mocks";

import { TemplateTagsSidebar } from "./TemplateTagsSidebar";

const SAMPLE_DB_ID = 1;
const WRITABLE_DB_ID = 2;

interface SetupOpts {
  canUseSampleDatabase?: boolean;
  withPreview?: boolean;
}

const setup = ({
  canUseSampleDatabase,
  withPreview = false,
}: SetupOpts = {}) => {
  const sampleDatabase = createMockDatabase({
    id: SAMPLE_DB_ID,
    name: "Sample Database",
    is_sample: true,
  });
  const writableDatabase = createMockDatabase({
    id: WRITABLE_DB_ID,
    name: "Writable Postgres",
    engine: "postgres",
  });
  const nativeQuery = Lib.toJsQuery(
    Lib.createTestNativeQuery(
      createMetadataProvider({
        databaseId: WRITABLE_DB_ID,
        metadata: createMockMetadata({
          databases: [sampleDatabase, writableDatabase],
        }),
      }),
      {
        query: "SELECT {{x}}",
        templateTags: { x: { "display-name": "X", type: "text" } },
      },
    ),
  );
  const card = createMockCard({
    query_type: "native",
    dataset_query: nativeQuery,
  });
  const state = createMockState({
    entities: createMockEntitiesState({
      databases: [sampleDatabase, writableDatabase],
    }),
  });
  const metadata = createMockMetadataFromState(state);
  const question = new Question(card, metadata);

  setupDatabasesEndpoints([sampleDatabase, writableDatabase]);
  setupSearchEndpoints([]);
  setupParameterValuesEndpoints({ values: [], has_more_values: false });

  const onChangeQuery = jest.fn<void, [Lib.Query]>();
  const onClose = jest.fn<void, []>();
  const setParameterValues = jest.fn<void, [Record<string, RowValue>]>();
  const originalQuery = question.query();
  const previewQuery = Lib.withNativeQuery(originalQuery, "SELECT {{x}} + 1");
  const preview = defer<void>();

  function Preview(): never {
    throw preview.promise;
  }

  function Harness() {
    const [query, setQuery] = useState(originalQuery);
    return (
      <>
        {withPreview && (
          <button onClick={() => startTransition(() => setQuery(previewQuery))}>
            Preview change
          </button>
        )}
        <Suspense fallback={<div>Loading preview</div>}>
          <TemplateTagsSidebar
            question={question.setQuery(query)}
            query={query}
            onChangeQuery={onChangeQuery}
            onClose={onClose}
            parameterValues={{}}
            setParameterValues={setParameterValues}
            canUseSampleDatabase={canUseSampleDatabase}
          />
          {query === previewQuery && <Preview />}
        </Suspense>
      </>
    );
  }

  renderWithProviders(<Harness />, { storeInitialState: state });
  return { onChangeQuery };
};

describe("TemplateTagsSidebar", () => {
  it("edits the visible query while a preview render is still suspended", async () => {
    const { onChangeQuery } = setup({ withPreview: true });
    await userEvent.click(
      screen.getByRole("button", { name: "Preview change" }),
    );

    const filterLabel = screen.getByDisplayValue("X");
    await userEvent.clear(filterLabel);
    await userEvent.type(filterLabel, "Revised label");
    await userEvent.tab();

    expect(onChangeQuery).toHaveBeenCalledTimes(1);
    const [editedQuery] = onChangeQuery.mock.calls[0];
    expect(Lib.rawNativeQuery(editedQuery)).toBe("SELECT {{x}}");
    expect(Lib.templateTags(editedQuery)[0]["display-name"]).toBe(
      "Revised label",
    );
  });

  it("hides the 'Try it' examples when the sample database can't be used, e.g. in transforms (metabase#78037)", async () => {
    setup({ canUseSampleDatabase: false });

    await userEvent.click(screen.getByRole("tab", { name: "Help" }));

    expect(
      screen.queryByRole("button", { name: "Try it" }),
    ).not.toBeInTheDocument();
  });

  it("shows the 'Try it' examples when the sample database is available", async () => {
    setup({});

    await userEvent.click(screen.getByRole("tab", { name: "Help" }));

    expect(
      screen.getAllByRole("button", { name: "Try it" }).length,
    ).toBeGreaterThan(0);
  });
});
