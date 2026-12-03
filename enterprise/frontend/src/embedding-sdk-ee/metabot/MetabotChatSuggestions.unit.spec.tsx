import fetchMock from "fetch-mock";

import { act, renderWithProviders, screen, waitFor } from "__support__/ui";
import { metabotApi } from "metabase/metabot/api";
import { getMetabotEntityId } from "metabase/metabot/state";
import type { SuggestedMetabotPrompt } from "metabase-types/api";

import { MetabotChatSuggestions } from "./MetabotChatSuggestions";

function makePrompt(id: number, prompt: string): SuggestedMetabotPrompt {
  return {
    id,
    metabot_id: 1,
    prompt,
    model: "metric",
    model_id: id,
    model_name: "Revenue",
    created_at: "2026-01-01T00:00:00Z",
    updated_at: "2026-01-01T00:00:00Z",
  };
}

it("keeps keyboard focus on the same prompt when recommendations reorder", async () => {
  const prompts = [makePrompt(1, "Show revenue"), makePrompt(2, "Show growth")];
  const metabot_id = getMetabotEntityId();
  fetchMock.get(`path:/api/metabot/metabot/${metabot_id}/prompt-suggestions`, {
    prompts,
    total: 2,
    limit: 3,
    offset: null,
  });
  const { store } = renderWithProviders(<MetabotChatSuggestions />);
  const revenue = await screen.findByRole("button", { name: "Show revenue" });
  revenue.focus();

  act(() => {
    store.dispatch(
      metabotApi.util.updateQueryData(
        "getSuggestedMetabotPrompts",
        { metabot_id, limit: 3, sample: true },
        (previous) => {
          previous.prompts.reverse();
        },
      ),
    );
  });

  await waitFor(() =>
    expect(screen.getAllByRole("button")[0]).toHaveTextContent("Show growth"),
  );
  expect(screen.getByRole("button", { name: "Show revenue" })).toHaveFocus();
});
