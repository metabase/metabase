import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { setupEntityIdEndpoint } from "__support__/server-mocks/entity-id";
import { act, renderWithProviders, screen, waitFor } from "__support__/ui";
import { defer } from "metabase/utils/promise";
import { createMockEntityId } from "metabase-types/api/mocks/entity-id";

import { AddressBox } from "./AddressBox";

const QUESTION_ENTITY_ID = createMockEntityId("abcdefghijklmnopqrstu");
const DASHBOARD_ENTITY_ID = createMockEntityId("dashboardentityid0001");
const COLLECTION_ENTITY_ID = createMockEntityId("collectionentityid001");
const UNKNOWN_ENTITY_ID = createMockEntityId("zzzzzzzzzzzzzzzzzzzzz");

function setup() {
  setupEntityIdEndpoint({
    card: { [QUESTION_ENTITY_ID]: 15 },
    dashboard: { [DASHBOARD_ENTITY_ID]: 21 },
    collection: { [COLLECTION_ENTITY_ID]: 8 },
  });
  const onOpen = jest.fn<void, [string, string]>();
  const { rerender } = renderWithProviders(
    <AddressBox linkText="/" frameKey="1:0" onOpen={onOpen} />,
  );
  function loadFrame(frameKey: string) {
    rerender(<AddressBox linkText="/" frameKey={frameKey} onOpen={onOpen} />);
  }

  return { onOpen, loadFrame, box: screen.getByLabelText("Address") };
}

async function typeAndEnter(box: HTMLElement, text: string) {
  await userEvent.clear(box);
  await userEvent.type(box, `${text}{Enter}`);
}

/** Holds back every translate answer until `release` is called. */
function holdTranslation() {
  const held = defer<void>();
  fetchMock.removeRoutes();
  fetchMock.post("path:/api/eid-translation/translate", async () => {
    await held.promise;
    return {
      entity_ids: {
        [QUESTION_ENTITY_ID]: { status: "ok", id: 15, type: "card" },
      },
    };
  });

  return async function release() {
    await act(async () => {
      held.resolve();
      await fetchMock.callHistory.flush(true);
    });
  };
}

describe("AddressBox", () => {
  it.each([
    ["question", QUESTION_ENTITY_ID, "question/15"],
    ["dashboard", DASHBOARD_ENTITY_ID, "dashboard/21"],
    ["collection", COLLECTION_ENTITY_ID, "collection/8"],
  ])(
    "opens the %s that has a pasted entity ID",
    async (_type, entityId, item) => {
      const { box, onOpen } = setup();

      await typeAndEnter(box, entityId);

      await waitFor(() =>
        expect(onOpen).toHaveBeenCalledWith(item, `/${item}`),
      );
      expect(onOpen).toHaveBeenCalledTimes(1);
    },
  );

  it("opens the not found page for an entity ID nothing has, keeping the typed text", async () => {
    const { box, onOpen } = setup();

    await typeAndEnter(box, UNKNOWN_ENTITY_ID);

    await waitFor(() =>
      expect(onOpen).toHaveBeenCalledWith("not-found", UNKNOWN_ENTITY_ID),
    );
    expect(onOpen).toHaveBeenCalledTimes(1);
    expect(box).toHaveValue(UNKNOWN_ENTITY_ID);
  });

  it("drops a slow answer once the frame has loaded something else", async () => {
    const { box, onOpen, loadFrame } = setup();
    const release = holdTranslation();

    await typeAndEnter(box, QUESTION_ENTITY_ID);
    loadFrame("2:0");
    await release();

    expect(onOpen).not.toHaveBeenCalled();
    expect(box).toHaveValue("/");
  });

  it("drops a slow answer once something else is typed", async () => {
    const { box, onOpen } = setup();
    const release = holdTranslation();

    await typeAndEnter(box, QUESTION_ENTITY_ID);
    await userEvent.type(box, "x");
    await release();

    expect(onOpen).not.toHaveBeenCalled();
    expect(box).toHaveValue(`${QUESTION_ENTITY_ID}x`);
  });

  it("asks again on Enter after a failed lookup", async () => {
    const { box, onOpen } = setup();
    fetchMock.removeRoutes();
    fetchMock.post("path:/api/eid-translation/translate", 500);

    await typeAndEnter(box, QUESTION_ENTITY_ID);
    await waitFor(() =>
      expect(onOpen).toHaveBeenLastCalledWith("not-found", QUESTION_ENTITY_ID),
    );

    fetchMock.removeRoutes();
    setupEntityIdEndpoint({ card: { [QUESTION_ENTITY_ID]: 15 } });
    await userEvent.type(box, "{Enter}");

    await waitFor(() =>
      expect(onOpen).toHaveBeenLastCalledWith("question/15", "/question/15"),
    );
  });
});
