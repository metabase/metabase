import userEvent from "@testing-library/user-event";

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
import * as Lib from "metabase-lib";
import { createMetadataProvider } from "metabase-lib/test-helpers";
import Question from "metabase-lib/v1/Question";
import { createMockCard, createMockDatabase } from "metabase-types/api/mocks";

import { TemplateTagsSidebar } from "./TemplateTagsSidebar";

const SAMPLE_DB_ID = 1;
const WRITABLE_DB_ID = 2;

interface SetupOpts {
  canUseSampleDatabase?: boolean;
  parametersAreUserVisible?: boolean;
  parametersCanBeRequired?: boolean;
}

const setup = ({
  canUseSampleDatabase,
  parametersAreUserVisible,
  parametersCanBeRequired,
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

  renderWithProviders(
    <TemplateTagsSidebar
      question={question}
      query={question.query()}
      onChangeQuery={jest.fn()}
      onClose={jest.fn()}
      parameterValues={{}}
      setParameterValues={jest.fn()}
      canUseSampleDatabase={canUseSampleDatabase}
      parametersAreUserVisible={parametersAreUserVisible}
      parametersCanBeRequired={parametersCanBeRequired}
    />,
    { storeInitialState: state },
  );
};

describe("TemplateTagsSidebar", () => {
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

  it("offers a variable's default value but not its widget label or a required setting when parameters are neither shown nor required", async () => {
    setup({ parametersAreUserVisible: false, parametersCanBeRequired: false });

    expect(await screen.findByText("Default value")).toBeInTheDocument();
    expect(screen.queryByText("Filter widget label")).not.toBeInTheDocument();
    expect(
      screen.queryByText("Always require a value"),
    ).not.toBeInTheDocument();
  });

  it("offers the required setting by default", async () => {
    setup({});

    expect(
      await screen.findByText("Always require a value"),
    ).toBeInTheDocument();
    expect(screen.getByText("Filter widget label")).toBeInTheDocument();
  });
});
