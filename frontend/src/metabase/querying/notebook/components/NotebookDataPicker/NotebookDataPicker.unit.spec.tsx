import userEvent from "@testing-library/user-event";

import { setupEnterprisePlugins } from "__support__/enterprise";
import { createMockMetadata } from "__support__/metadata";
import {
  setupCardEndpoints,
  setupCardQueryMetadataEndpoint,
  setupDatabasesEndpoints,
  setupEmbeddingDataPickerDecisionEndpoints,
  setupLibraryEndpoints,
  setupSearchEndpoints,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import { renderWithProviders, screen, waitFor } from "__support__/ui";
import { CardMetadataOverridesContext } from "metabase/metadata-store";
import { reinitialize } from "metabase/plugins";
import * as Lib from "metabase-lib";
import Question from "metabase-lib/v1/Question";
import {
  createMockCard,
  createMockCardQueryMetadata,
  createMockModelResult,
  createMockUser,
} from "metabase-types/api/mocks";
import {
  SAMPLE_DB_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import { NotebookDataPicker } from "./NotebookDataPicker";

const CARD_ID = 1;
const STORED_CARD = createMockCard({
  id: CARD_ID,
  name: "Orders model",
  type: "model",
  database_id: SAMPLE_DB_ID,
});

interface SetupOpts {
  hasOverrides: boolean;
}

function setup({ hasOverrides }: SetupOpts) {
  const database = createSampleDatabase();
  const settings = mockSettings();
  setupLibraryEndpoints({ hasLibrary: false });
  setupEmbeddingDataPickerDecisionEndpoints("flat");
  setupSearchEndpoints([
    createMockModelResult({ id: CARD_ID, name: STORED_CARD.name }),
  ]);
  setupDatabasesEndpoints([database]);
  setupCardEndpoints(STORED_CARD);
  setupCardQueryMetadataEndpoint(
    STORED_CARD,
    createMockCardQueryMetadata({ databases: [database] }),
  );

  const onChange = jest.fn<
    void,
    [Lib.TableMetadata | Lib.CardMetadata, Lib.MetadataProvider]
  >();
  const picker = (
    <NotebookDataPicker
      title="Pick your starting data"
      query={Question.create({ metadata: createMockMetadata() }).query()}
      stageIndex={0}
      table={undefined}
      canChangeDatabase
      hasMetrics={false}
      isDisabled={false}
      isOpened={false}
      setIsOpened={jest.fn()}
      onChange={onChange}
      columnPicker={null}
    />
  );

  renderWithProviders(
    hasOverrides ? (
      <CardMetadataOverridesContext.Provider
        value={[{ ...STORED_CARD, name: "Frozen model" }]}
      >
        {picker}
      </CardMetadataOverridesContext.Provider>
    ) : (
      picker
    ),
    {
      storeInitialState: createMockState({
        // A tenant user gets the embedding data picker, whose list is open at once.
        currentUser: createMockUser({ tenant_id: 1 }),
        settings,
      }),
    },
  );

  return { onChange };
}

async function pickedCardName(onChange: ReturnType<typeof setup>["onChange"]) {
  await userEvent.click(
    await screen.findByRole("link", { name: "Orders model" }),
  );
  await waitFor(() => expect(onChange).toHaveBeenCalledTimes(1));
  const [card, metadataProvider] = onChange.mock.calls[0];
  const query = Lib.queryFromTableOrCardMetadata(metadataProvider, card);
  return Lib.displayInfo(query, -1, card).displayName;
}

describe("NotebookDataPicker", () => {
  beforeEach(() => {
    setupEnterprisePlugins();
  });

  afterEach(() => {
    reinitialize();
  });

  it("builds the provider of a picked card with the card metadata overrides in effect", async () => {
    const { onChange } = setup({ hasOverrides: true });

    expect(await pickedCardName(onChange)).toBe("Frozen model");
  });

  it("builds the provider of a picked card from the stored card without overrides", async () => {
    const { onChange } = setup({ hasOverrides: false });

    expect(await pickedCardName(onChange)).toBe("Orders model");
  });
});
