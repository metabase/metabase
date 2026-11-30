import userEvent from "@testing-library/user-event";

import { setupEntityIdEndpoint } from "__support__/server-mocks/entity-id";
import { renderWithProviders, screen, waitFor } from "__support__/ui";
import { createMockEntityId } from "metabase-types/api/mocks/entity-id";

import { AddressBox } from "./AddressBox";

const QUESTION_ENTITY_ID = createMockEntityId("abcdefghijklmnopqrstu");
const DASHBOARD_ENTITY_ID = createMockEntityId("dashboardentityid0001");
const UNKNOWN_ENTITY_ID = createMockEntityId("zzzzzzzzzzzzzzzzzzzzz");

const NOT_A_LINK_ERROR =
  "Paste a Metabase link, an entity ID, or a numeric ID.";
const UNKNOWN_ENTITY_ID_ERROR =
  "No question, dashboard, or collection has this entity ID.";

interface SetupOpts {
  linkText?: string;
  frameKey?: string | null;
}

function setup({ linkText = "/question/3", frameKey = "1:0" }: SetupOpts = {}) {
  setupEntityIdEndpoint({
    card: { [QUESTION_ENTITY_ID]: 15 },
    dashboard: { [DASHBOARD_ENTITY_ID]: 21 },
  });
  const onOpen = jest.fn();
  const view = renderWithProviders(
    <AddressBox linkText={linkText} frameKey={frameKey} onOpen={onOpen} />,
  );

  return { onOpen, box: screen.getByLabelText("Address"), ...view };
}

async function typeAndEnter(box: HTMLElement, text: string) {
  await userEvent.clear(box);
  await userEvent.type(box, `${text}{Enter}`);
}

describe("AddressBox", () => {
  it("follows the frame to a new path, and back to the path, with no error, after a reload at the same one", async () => {
    const { box, onOpen, rerender } = setup({ linkText: "/question/3" });
    await typeAndEnter(box, "hello");
    await screen.findByText(NOT_A_LINK_ERROR);

    rerender(
      <AddressBox linkText="/question/3" frameKey="1:1" onOpen={onOpen} />,
    );
    expect(box).toHaveValue("/question/3");
    expect(screen.queryByText(NOT_A_LINK_ERROR)).not.toBeInTheDocument();

    rerender(
      <AddressBox linkText="/question/9" frameKey="1:1" onOpen={onOpen} />,
    );
    expect(box).toHaveValue("/question/9");
  });

  it("opens a pasted link as the question it names", async () => {
    const { box, onOpen } = setup();

    await typeAndEnter(box, "http://localhost:3000/question/7-orders");

    expect(onOpen).toHaveBeenCalledTimes(1);
    expect(onOpen).toHaveBeenCalledWith("question/7");
  });

  it("opens the question with a numeric ID directly", async () => {
    const { box, onOpen } = setup();

    await typeAndEnter(box, "42");

    expect(onOpen).toHaveBeenCalledTimes(1);
    expect(onOpen).toHaveBeenCalledWith("question/42");
  });

  it("opens the question that has a pasted entity ID", async () => {
    const { box, onOpen } = setup();

    await typeAndEnter(box, QUESTION_ENTITY_ID);

    await waitFor(() => expect(onOpen).toHaveBeenCalledWith("question/15"));
    expect(onOpen).toHaveBeenCalledTimes(1);
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  it.each([
    ["nothing's", UNKNOWN_ENTITY_ID, UNKNOWN_ENTITY_ID_ERROR],
    ["a dashboard's", DASHBOARD_ENTITY_ID, NOT_A_LINK_ERROR],
  ])(
    "says what is wrong with an entity ID that is %s, and keeps the text",
    async (_description, entityId, error) => {
      const { box, onOpen } = setup();

      await typeAndEnter(box, entityId);

      expect(await screen.findByText(error)).toBeVisible();
      expect(box).toHaveValue(entityId);
      expect(onOpen).not.toHaveBeenCalled();
    },
  );

  it("says what to paste for text that is no link, keeps the text, and clears the error once the text changes", async () => {
    const { box, onOpen } = setup();

    await typeAndEnter(box, "hello");

    expect(await screen.findByText(NOT_A_LINK_ERROR)).toBeVisible();
    expect(box).toHaveValue("hello");
    expect(onOpen).not.toHaveBeenCalled();

    await userEvent.type(box, "x");

    expect(screen.queryByText(NOT_A_LINK_ERROR)).not.toBeInTheDocument();
  });
});
