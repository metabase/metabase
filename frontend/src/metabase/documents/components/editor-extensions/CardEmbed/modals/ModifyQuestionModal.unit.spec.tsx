import { setupDatabasesEndpoints } from "__support__/server-mocks";
import { createMockSettingsState } from "__support__/state";
import { createMockEntitiesState } from "__support__/store";
import { renderWithProviders, screen } from "__support__/ui";
import { createRequiredFilterDatabase } from "metabase/querying/required-filter/test-utils";
import * as Lib from "metabase-lib";
import { SAMPLE_PROVIDER } from "metabase-lib/test-helpers";
import type { Database } from "metabase-types/api";
import { createMockCard, createMockSettings } from "metabase-types/api/mocks";
import {
  ORDERS_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import { ModifyQuestionModal } from "./ModifyQuestionModal";

const CARD = createMockCard({
  id: 1,
  dataset_query: Lib.createTestJsQuery(SAMPLE_PROVIDER, {
    stages: [{ source: { type: "table", id: ORDERS_ID } }],
  }),
});

function setup({ database }: { database: Database }) {
  setupDatabasesEndpoints([database]);

  renderWithProviders(
    <ModifyQuestionModal
      card={CARD}
      isOpen
      onClose={jest.fn()}
      onSave={jest.fn()}
    />,
    {
      storeInitialState: {
        entities: createMockEntitiesState({
          databases: [database],
          questions: [CARD],
        }),
        settings: createMockSettingsState(createMockSettings()),
      },
    },
  );
}

describe("ModifyQuestionModal", () => {
  it("asks for the required filter and disables saving until it has a value", async () => {
    setup({ database: createRequiredFilterDatabase() });

    expect(
      await screen.findByText("Add a filter on Created At (required)"),
    ).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Save and use" })).toBeDisabled();
  });

  it("allows saving a question on a Table with no rule", async () => {
    setup({ database: createSampleDatabase() });

    expect(
      await screen.findByRole("button", { name: "Save and use" }),
    ).toBeEnabled();
  });
});
