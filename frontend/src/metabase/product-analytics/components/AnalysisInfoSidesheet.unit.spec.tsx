import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";
import type { ReactNode } from "react";

import { createMockMetadata } from "__support__/metadata";
import {
  findRequestBodies,
  setupCardEndpoints,
  setupEntityRevisionsEndpoint,
  setupRevertRevisionEndpoint,
  setupUpdateCardEndpointWithError,
} from "__support__/server-mocks";
import { createMockState } from "__support__/state";
import {
  act,
  renderWithProviders,
  screen,
  waitFor,
  waitForSidesheetToOpen,
  within,
} from "__support__/ui";
import { Api, useGetCardQuery } from "metabase/api";
import { idTag } from "metabase/api/tags";
import { Route } from "metabase/router";
import Question from "metabase-lib/v1/Question";
import type { Card, CardId } from "metabase-types/api";
import {
  createMockCard,
  createMockRevision,
  createMockUser,
} from "metabase-types/api/mocks";

import { AnalysisInfoSidesheet } from "./AnalysisInfoSidesheet";

const CREATED = createMockRevision({
  id: 1,
  description: "created this",
  timestamp: "2026-05-14T10:00:00Z",
});

const CHANGED = createMockRevision({
  id: 2,
  description: "changed the display",
  timestamp: "2026-05-16T10:00:00Z",
  is_creation: false,
});

const createAnalysisCard = (opts: Partial<Card> = {}) =>
  createMockCard({
    id: 7,
    name: "Weekly habit",
    type: "product-analysis",
    description: "How often people come back",
    can_write: true,
    ...opts,
  });

type LoadedCardProps = {
  id: CardId;
  children: (card: Card) => ReactNode;
};

const LoadedCard = ({ id, children }: LoadedCardProps) => {
  const { data: card } = useGetCardQuery({ id });
  return card !== undefined ? children(card) : null;
};

type SetupOpts = {
  card?: Card;
  isCardLoaded?: boolean;
  hasUpdateError?: boolean;
};

const setup = async ({
  card = createAnalysisCard(),
  isCardLoaded = false,
  hasUpdateError = false,
}: SetupOpts = {}) => {
  setupEntityRevisionsEndpoint("card", card.id, [CHANGED, CREATED]);
  setupRevertRevisionEndpoint(CREATED);
  if (hasUpdateError) {
    setupUpdateCardEndpointWithError(card.id);
  } else {
    setupCardEndpoints(card);
  }
  const onReverted = jest.fn<void, []>();
  const onClose = jest.fn<void, []>();

  const renderSidesheet = (card: Card) => (
    <AnalysisInfoSidesheet
      card={card}
      question={new Question(card, createMockMetadata({}))}
      onReverted={onReverted}
      onClose={onClose}
    />
  );
  const { store } = renderWithProviders(
    <Route
      path="*"
      element={
        isCardLoaded ? (
          <LoadedCard id={card.id}>{renderSidesheet}</LoadedCard>
        ) : (
          renderSidesheet(card)
        )
      }
    />,
    {
      withRouter: true,
      withUndos: true,
      storeInitialState: createMockState({ currentUser: createMockUser() }),
    },
  );
  await waitForSidesheetToOpen();
  await screen.findByTestId("analysis-history-list");

  return { card, store, onReverted, onClose };
};

const getUpdateBodies = (card: Card) =>
  findRequestBodies({ method: "PUT", urlSuffix: `/api/card/${card.id}` });

const changeDescription = async (description: string) => {
  await userEvent.click(screen.getByTestId("editable-text"));
  const input = screen.getByPlaceholderText("Add description");
  await userEvent.clear(input);
  if (description !== "") {
    await userEvent.type(input, description);
  }
  await userEvent.tab();
};

describe("AnalysisInfoSidesheet", () => {
  it("shows the description, the details and the history", async () => {
    await setup();

    expect(screen.getByRole("heading", { name: "Info" })).toBeInTheDocument();
    expect(screen.getByText("How often people come back")).toBeInTheDocument();
    expect(screen.getByText("Saved in")).toBeInTheDocument();
    const history = screen.getByTestId("analysis-history-list");
    expect(within(history).getByText(/changed the display/)).toBeVisible();
    expect(within(history).getByText(/created this/)).toBeVisible();
  });

  it("saves a new description", async () => {
    const { card } = await setup();

    await changeDescription("Days active per week");

    await waitFor(async () =>
      expect(await getUpdateBodies(card)).toEqual([
        { description: "Days active per week" },
      ]),
    );
  });

  it("saves a cleared description as none", async () => {
    const { card } = await setup();

    await changeDescription("");

    await waitFor(async () =>
      expect(await getUpdateBodies(card)).toEqual([{ description: null }]),
    );
  });

  it("says when the description can't be saved", async () => {
    await setup({ hasUpdateError: true });

    await changeDescription("Days active per week");

    expect(
      await screen.findByText("Couldn't update the description"),
    ).toBeInTheDocument();
  });

  it("shows no description once a restore clears it", async () => {
    const { card, store } = await setup({ isCardLoaded: true });
    expect(screen.getByText("How often people come back")).toBeInTheDocument();

    fetchMock.modifyRoute(`card-${card.id}-get`, {
      response: { ...card, description: null },
    });
    act(() => {
      store.dispatch(Api.util.invalidateTags([idTag("card", card.id)]));
    });

    expect(await screen.findByPlaceholderText("Add description")).toHaveValue(
      "",
    );
    expect(
      screen.queryByText("How often people come back"),
    ).not.toBeInTheDocument();
  });

  it("tells its parent once a version is restored", async () => {
    const { card, onReverted } = await setup();

    await userEvent.click(screen.getByTestId("question-revert-button"));

    await waitFor(() => expect(onReverted).toHaveBeenCalledTimes(1));
    const call = fetchMock.callHistory.lastCall("path:/api/revision/revert");
    expect(await call?.request?.json()).toEqual({
      entity: "card",
      id: card.id,
      revision_id: CREATED.id,
    });
  });

  it.each([
    { name: "without write access", card: { can_write: false } },
    { name: "for a trashed analysis", card: { archived: true } },
  ])("is read-only $name", async ({ card }) => {
    await setup({ card: createAnalysisCard({ ...card, description: null }) });

    expect(screen.getByPlaceholderText("No description")).toBeDisabled();
    expect(
      screen.queryByTestId("question-revert-button"),
    ).not.toBeInTheDocument();
  });

  it("closes", async () => {
    const { onClose } = await setup();

    await userEvent.click(screen.getByRole("button", { name: "Close" }));

    await waitFor(() => expect(onClose).toHaveBeenCalledTimes(1));
  });
});
