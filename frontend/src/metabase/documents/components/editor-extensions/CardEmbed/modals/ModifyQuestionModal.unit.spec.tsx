import userEvent from "@testing-library/user-event";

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

type SetupOpts = {
  database: Database;
};

function setup({ database }: SetupOpts) {
  setupDatabasesEndpoints([database]);
  const onClose = jest.fn<void, []>();
  const onSave = jest.fn<void, [{ card_id: number }]>();

  renderWithProviders(
    <ModifyQuestionModal
      card={CARD}
      isOpen
      onClose={onClose}
      onSave={onSave}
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

  return { onClose, onSave };
}

describe("ModifyQuestionModal", () => {
  it("asks for the required filter and disables saving until it has a value", async () => {
    setup({ database: createRequiredFilterDatabase() });

    const prompt = await screen.findByText(
      "Add a filter on Created At (required)",
    );
    expect(prompt).toBeInTheDocument();
    expect(screen.getByRole("button", { name: "Save and use" })).toBeDisabled();

    await userEvent.click(prompt);
    await userEvent.click(await screen.findByText("Relative date range…"));
    await userEvent.click(screen.getByRole("button", { name: "Add filter" }));

    expect(
      await screen.findByRole("button", { name: "Save and use" }),
    ).toBeEnabled();
  });

  it("allows saving a question on a Table with no rule", async () => {
    setup({ database: createSampleDatabase() });

    expect(
      await screen.findByRole("button", { name: "Save and use" }),
    ).toBeEnabled();
  });
});
