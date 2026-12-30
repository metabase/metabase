import { createMockSettingsState } from "__support__/state";
import { createMockEntitiesState } from "__support__/store";
import {
  renderHookWithProviders,
  renderWithProviders,
  screen,
} from "__support__/ui";
import * as Lib from "metabase-lib";
import { createMockCard, createMockSettings } from "metabase-types/api/mocks";
import {
  SAMPLE_DB_ID,
  createSampleDatabase,
} from "metabase-types/api/mocks/presets";

import {
  CardMetadataOverridesContext,
  useMetadataProvider,
  useQuestionFromCard,
  useQuestionFromCardBuilder,
  useQuestionFromOptsBuilder,
} from "./provider";

const storeInitialState = {
  entities: createMockEntitiesState({ databases: [createSampleDatabase()] }),
  settings: createMockSettingsState(createMockSettings()),
};

describe("the question builder hooks", () => {
  it.each([
    ["useQuestionFromCardBuilder", useQuestionFromCardBuilder],
    ["useQuestionFromOptsBuilder", useQuestionFromOptsBuilder],
  ])("%s returns a builder that survives a re-render", (_name, useHook) => {
    const { result, rerender } = renderHookWithProviders(() => useHook(), {
      storeInitialState,
    });
    const first = result.current;

    rerender();

    // A dependency array holding this must not change on every render.
    expect(result.current === first).toBe(true);
  });
});

describe("useQuestionFromCard", () => {
  it("returns a question that survives a re-render", () => {
    const card = createMockCard({ id: 1 });
    const { result, rerender } = renderHookWithProviders(
      () => useQuestionFromCard(card),
      { storeInitialState },
    );
    const first = result.current;

    rerender();

    expect(result.current).toBe(first);
    expect(first.id()).toBe(1);
  });

  it("returns undefined without a card", () => {
    const { result } = renderHookWithProviders(
      () => useQuestionFromCard(undefined),
      { storeInitialState },
    );

    expect(result.current).toBeUndefined();
  });
});

describe("useMetadataProvider", () => {
  const CARD_ID = 98;
  const storedCard = createMockCard({
    id: CARD_ID,
    name: "Live",
    database_id: SAMPLE_DB_ID,
  });

  function CardName() {
    const metadataProvider = useMetadataProvider(SAMPLE_DB_ID);
    const card = Lib.cardMetadata(metadataProvider, CARD_ID);
    if (card == null) {
      return null;
    }
    const query = Lib.queryFromTableOrCardMetadata(metadataProvider, card);
    return <div>{Lib.displayInfo(query, -1, card).displayName}</div>;
  }

  const cardStoreState = {
    ...storeInitialState,
    entities: createMockEntitiesState({
      databases: [createSampleDatabase()],
      questions: [storedCard],
    }),
  };

  it("uses the card metadata overrides of the context", () => {
    renderWithProviders(
      <CardMetadataOverridesContext.Provider
        value={[{ ...storedCard, name: "Frozen" }]}
      >
        <CardName />
      </CardMetadataOverridesContext.Provider>,
      { storeInitialState: cardStoreState },
    );

    expect(screen.getByText("Frozen")).toBeInTheDocument();
  });

  it("uses the stored card without overrides", () => {
    renderWithProviders(<CardName />, { storeInitialState: cardStoreState });

    expect(screen.getByText("Live")).toBeInTheDocument();
  });
});
