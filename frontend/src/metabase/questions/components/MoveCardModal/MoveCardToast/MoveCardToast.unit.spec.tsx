import { setupCollectionByIdEndpoint } from "__support__/server-mocks";
import { renderWithProviders, screen } from "__support__/ui";
import type { CardType } from "metabase-types/api";
import { createMockCard, createMockCollection } from "metabase-types/api/mocks";

import MoveCardToast from "./MoveCardToast";

const COLLECTION = createMockCollection({ id: 10, name: "Growth" });

type SetupOpts = {
  type: CardType;
};

const setup = ({ type }: SetupOpts) => {
  setupCollectionByIdEndpoint({ collections: [COLLECTION] });
  renderWithProviders(
    <MoveCardToast
      card={createMockCard({ type })}
      destination={{ model: "collection", id: COLLECTION.id }}
    />,
  );
};

describe("MoveCardToast", () => {
  it.each<[CardType, string]>([
    ["question", "Question moved to Growth"],
    ["model", "Model moved to Growth"],
    ["metric", "Metric moved to Growth"],
    ["product-analysis", "Analysis moved to Growth"],
  ])("says where a %s moved to", async (type, text) => {
    setup({ type });

    expect(await screen.findByRole("link", { name: "Growth" })).toBeVisible();
    expect(screen.getByTestId("move-card-toast")).toHaveTextContent(text);
  });
});
