import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupRevisionsEndpoints,
  setupUpdateCardEndpointWithError,
  setupUsersEndpoints,
} from "__support__/server-mocks";
import { setupListNotificationEndpoints } from "__support__/server-mocks/notification";
import { screen, within } from "__support__/ui";
import { registerVisualizations } from "metabase/visualizations/register";
import {
  createMockCard,
  createMockUserListResult,
} from "metabase-types/api/mocks";

import { TEST_STRUCTURED_CARD, setup } from "./test-utils";

registerVisualizations();

async function setupWithFailingSave() {
  const card = createMockCard({
    ...TEST_STRUCTURED_CARD,
    name: "Orders",
    description: null,
    can_write: true,
  });

  // Registered before `setup` so this route wins over its static card mocks.
  setupUpdateCardEndpointWithError(card.id, {
    status: 404,
    body: "Not found.",
  });
  setupRevisionsEndpoints([]);
  setupUsersEndpoints([createMockUserListResult()]);
  setupListNotificationEndpoints({ card_id: card.id }, []);

  await setup({ card, withUndos: true });

  return { card };
}

describe("QueryBuilder > inline save errors", () => {
  it("shows an error toast when renaming the question fails", async () => {
    const { card } = await setupWithFailingSave();

    await userEvent.type(
      screen.getByTestId("saved-question-header-title"),
      "!",
    );
    await userEvent.tab();

    expect(
      await within(await screen.findByTestId("toast-undo")).findByText(
        "Couldn't save your changes",
      ),
    ).toBeInTheDocument();
    expect(
      fetchMock.callHistory.calls(`path:/api/card/${card.id}`, {
        method: "PUT",
      }),
    ).toHaveLength(1);
  });

  it("shows an error toast when saving the description fails", async () => {
    const { card } = await setupWithFailingSave();

    await userEvent.click(screen.getByTestId("qb-header-info-button"));
    const sidesheet = await screen.findByTestId("sidesheet");
    await userEvent.type(
      within(sidesheet).getByPlaceholderText("Add description"),
      "foo",
    );
    await userEvent.tab();

    expect(
      await within(await screen.findByTestId("toast-undo")).findByText(
        "Couldn't save your changes",
      ),
    ).toBeInTheDocument();
    expect(
      fetchMock.callHistory.calls(`path:/api/card/${card.id}`, {
        method: "PUT",
      }),
    ).toHaveLength(1);
  });
});
