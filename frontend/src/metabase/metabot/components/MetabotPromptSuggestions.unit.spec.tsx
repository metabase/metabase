import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { act, screen } from "__support__/ui";
import { listTag } from "metabase/api/tags";

import { metabotApi } from "../api";
import {
  createSuggestedPrompt,
  lastReqBody,
  mockAgentEndpoint,
  setup,
  whoIsYourFavoriteResponse,
} from "../tests/utils";

import { Metabot } from "./Metabot";
import { MetabotAsk } from "./MetabotAsk";

const ORDERS = { id: 10, prompt: "Show orders" };
const SALES = { id: 20, prompt: "Show sales" };
const PRODUCTS = { id: 30, prompt: "Show products" };

it.each([
  { name: "sidebar", ui: <Metabot /> },
  { name: "greeting", ui: <MetabotAsk /> },
])(
  "keeps a suggested prompt focused when new suggestions reach the $name",
  async ({ ui }) => {
    const { store } = setup({ ui, promptSuggestions: [ORDERS, SALES] });
    const agent = mockAgentEndpoint({ events: whoIsYourFavoriteResponse });
    const sales = await screen.findByRole("button", { name: /Show sales/ });
    sales.focus();

    fetchMock.modifyRoute("metabot-prompt-suggestions", {
      response: {
        prompts: [PRODUCTS, ORDERS, SALES].map(createSuggestedPrompt),
        offset: 0,
        limit: 3,
        total: 3,
      },
    });
    act(() =>
      store.dispatch(
        metabotApi.util.invalidateTags([listTag("metabot-prompt-suggestions")]),
      ),
    );
    expect(
      await screen.findByRole("button", { name: /Show products/ }),
    ).toBeVisible();
    expect(screen.getByRole("button", { name: /Show sales/ })).toHaveFocus();

    await userEvent.keyboard("{Enter}");
    expect(await lastReqBody(agent)).toMatchObject({ message: "Show sales" });
  },
);
