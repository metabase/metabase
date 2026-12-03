import userEvent from "@testing-library/user-event";

import { setupCardEndpoints } from "__support__/server-mocks";
import { renderWithProviders, screen, waitFor } from "__support__/ui";
import * as Analytics from "metabase/analytics";
import type { Card } from "metabase-types/api";
import {
  createMockCard,
  createMockProductAnalysis,
} from "metabase-types/api/mocks";

import { ArchiveCardModal } from "./ArchiveCardModal";

type SetupOpts = {
  card: Card;
};

const setup = ({ card }: SetupOpts) => {
  setupCardEndpoints(card);
  const onClose = jest.fn<void, []>();
  renderWithProviders(<ArchiveCardModal card={card} onClose={onClose} />);
  return { onClose };
};

const createMockAnalysisCard = (opts?: Partial<Card>) =>
  createMockCard({
    id: 7,
    name: "Weekly habit",
    type: "product-analysis",
    product_analysis: createMockProductAnalysis(),
    ...opts,
  });

describe("ArchiveCardModal", () => {
  it("names an analysis in the title and message", () => {
    setup({ card: createMockAnalysisCard() });

    expect(
      screen.getByText("Move this analysis to trash?"),
    ).toBeInTheDocument();
    expect(
      screen.getByText(
        "This analysis will be removed from any dashboards or alerts using it.",
      ),
    ).toBeInTheDocument();
  });

  it("says an analysis saved in a dashboard leaves that dashboard", () => {
    setup({ card: createMockAnalysisCard({ dashboard_id: 1 }) });

    expect(
      screen.getByText(
        "This analysis will be removed from its dashboard and any alerts using it.",
      ),
    ).toBeInTheDocument();
  });

  it("reports moving an analysis to the trash as a product analysis", async () => {
    const trackSchemaEvent = jest.spyOn(Analytics, "trackSchemaEvent");
    const { onClose } = setup({ card: createMockAnalysisCard() });

    await userEvent.click(
      screen.getByRole("button", { name: "Move to trash" }),
    );

    await waitFor(() => expect(onClose).toHaveBeenCalled());
    expect(trackSchemaEvent).toHaveBeenCalledWith("simple_event", {
      event: "moved-to-trash",
      event_detail: "product-analysis",
      target_id: 7,
      triggered_from: "detail_page",
      duration_ms: expect.any(Number),
      result: "success",
    });
  });
});
