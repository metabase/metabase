import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupCardEndpoints } from "__support__/server-mocks";
import { renderWithProviders, screen, waitFor } from "__support__/ui";
import type { Card, CardType } from "metabase-types/api";
import { createMockCard } from "metabase-types/api/mocks";

import { ArchiveCardModal } from "./ArchiveCardModal";

type SetupOpts = {
  card: Card;
};

const setup = ({ card }: SetupOpts) => {
  setupCardEndpoints(card);
  const onClose = jest.fn<void, []>();
  renderWithProviders(<ArchiveCardModal card={card} onClose={onClose} />, {
    withUndos: true,
  });
  return { onClose };
};

describe("ArchiveCardModal", () => {
  it.each<[CardType, string, string]>([
    [
      "question",
      "Move this question to trash?",
      "This question will be removed from any dashboards or alerts using it.",
    ],
    [
      "model",
      "Move this model to trash?",
      "This model will be removed from any dashboards or alerts using it.",
    ],
    [
      "metric",
      "Move this metric to trash?",
      "This metric will be removed from any dashboards or alerts using it.",
    ],
    [
      "product-analysis",
      "Move this analysis to trash?",
      "This analysis will be removed from any dashboards or alerts using it.",
    ],
  ])("asks to move a %s to the trash", (type, title, message) => {
    setup({ card: createMockCard({ type }) });

    expect(screen.getByRole("heading", { name: title })).toBeInTheDocument();
    expect(screen.getByText(message)).toBeInTheDocument();
  });

  it("says that an analysis saved in a dashboard leaves that dashboard", () => {
    setup({
      card: createMockCard({ type: "product-analysis", dashboard_id: 5 }),
    });

    expect(
      screen.getByText(
        "This analysis will be removed from its dashboard and any alerts using it.",
      ),
    ).toBeInTheDocument();
  });

  it("moves an analysis to the trash, and closes", async () => {
    const card = createMockCard({ id: 7, type: "product-analysis" });
    const { onClose } = setup({ card });

    await userEvent.click(
      screen.getByRole("button", { name: "Move to trash" }),
    );

    await waitFor(() => expect(onClose).toHaveBeenCalled());
    const request = fetchMock.callHistory.lastCall(`card-${card.id}-put`);
    const body: unknown = JSON.parse(String(request?.options.body));
    expect(body).toEqual({ archived: true });
  });
});
