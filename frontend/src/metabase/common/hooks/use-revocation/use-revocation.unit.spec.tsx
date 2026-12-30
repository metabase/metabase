import userEvent from "@testing-library/user-event";

import { renderWithProviders, screen, waitFor, within } from "__support__/ui";
import { NetworkError } from "metabase/api/client";

import { useRevocation } from "./use-revocation";

type Request = { ids: string[] };

const REQUEST: Request = { ids: ["first", "second"] };

const MESSAGES = {
  revoked: (count: number) => `Revoked ${count} items`,
  raced: (count: number) => `${count} new items arrived while revoking`,
  failed: () => "Could not revoke items.",
};

const MESSAGES_NAMING_THE_REQUEST = {
  revoked: (count: number, { ids }: Request) =>
    `Revoked ${count} of ${ids.join(", ")}`,
  raced: (count: number, { ids }: Request) =>
    `${count} came back to ${ids.join(", ")}`,
  failed: ({ ids }: Request) => `Could not revoke ${ids.join(", ")}.`,
};

const MESSAGES_WITHOUT_RACE = {
  revoked: MESSAGES.revoked,
  failed: MESSAGES.failed,
};

type SetupOpts = {
  remaining?: number;
  error?: unknown;
  messages?:
    | typeof MESSAGES
    | typeof MESSAGES_NAMING_THE_REQUEST
    | typeof MESSAGES_WITHOUT_RACE;
};

const setup = ({
  remaining = 0,
  error,
  messages = MESSAGES,
}: SetupOpts = {}) => {
  function respondWith<TResult>(result: TResult) {
    return jest.fn((_request: Request) => ({
      unwrap: () =>
        error === undefined ? Promise.resolve(result) : Promise.reject(error),
    }));
  }
  const revocation =
    "raced" in messages
      ? { revoke: respondWith({ revoked: 2, remaining }), messages }
      : { revoke: respondWith({ revoked: 2 }), messages };
  const { revoke } = revocation;
  const onRevoked = jest.fn();

  const Harness = () => {
    const { confirmModal, confirmRevoke } = useRevocation({
      ...revocation,
      onRevoked,
    });
    return (
      <>
        <button
          onClick={() =>
            confirmRevoke({
              title: "Revoke 2 items?",
              message: "This can't be undone.",
              request: REQUEST,
            })
          }
        >
          Start
        </button>
        {confirmModal}
      </>
    );
  };

  renderWithProviders(<Harness />, { withUndos: true });

  return { revoke, onRevoked };
};

const startRevoke = async () => {
  await userEvent.click(screen.getByRole("button", { name: "Start" }));
  return screen.findByTestId("confirm-modal");
};

const confirmRevoke = async () => {
  const modal = await startRevoke();
  await userEvent.click(within(modal).getByRole("button", { name: "Revoke" }));
};

describe("useRevocation", () => {
  it("asks for confirmation before revoking anything", async () => {
    const { revoke } = setup();

    const modal = await startRevoke();

    expect(within(modal).getByText("Revoke 2 items?")).toBeInTheDocument();
    expect(
      within(modal).getByText("This can't be undone."),
    ).toBeInTheDocument();
    expect(revoke).not.toHaveBeenCalled();
  });

  it("revokes once confirmed, reporting how many went", async () => {
    const { revoke, onRevoked } = setup();

    await confirmRevoke();

    expect(await screen.findByText("Revoked 2 items")).toBeInTheDocument();
    expect(revoke).toHaveBeenCalledWith(REQUEST);
    expect(onRevoked).toHaveBeenCalledWith(REQUEST);
    expect(
      screen.queryByText(/arrived while revoking/),
    ).not.toBeInTheDocument();
  });

  it("warns when more arrived while the revoke was running", async () => {
    setup({ remaining: 3 });

    await confirmRevoke();

    expect(await screen.findByText("Revoked 2 items")).toBeInTheDocument();
    expect(
      await screen.findByText("3 new items arrived while revoking"),
    ).toBeInTheDocument();
  });

  it("reports only success for a revoke that leaves nothing behind", async () => {
    const { onRevoked } = setup({ messages: MESSAGES_WITHOUT_RACE });

    await confirmRevoke();

    expect(await screen.findByText("Revoked 2 items")).toBeInTheDocument();
    expect(onRevoked).toHaveBeenCalledWith(REQUEST);
  });

  it("passes the request to messages that take it", async () => {
    setup({ remaining: 1, messages: MESSAGES_NAMING_THE_REQUEST });

    await confirmRevoke();

    expect(
      await screen.findByText("Revoked 2 of first, second"),
    ).toBeInTheDocument();
    expect(
      await screen.findByText("1 came back to first, second"),
    ).toBeInTheDocument();
  });

  it("passes the request to a failure message that takes it", async () => {
    setup({ error: { status: 500 }, messages: MESSAGES_NAMING_THE_REQUEST });

    await confirmRevoke();

    expect(
      await screen.findByText("Could not revoke first, second."),
    ).toBeInTheDocument();
  });

  it("revokes nothing when the confirmation is cancelled", async () => {
    const { revoke, onRevoked } = setup();

    const modal = await startRevoke();
    await userEvent.click(
      within(modal).getByRole("button", { name: "Cancel" }),
    );

    await waitFor(() => {
      expect(screen.queryByTestId("confirm-modal")).not.toBeInTheDocument();
    });
    expect(revoke).not.toHaveBeenCalled();
    expect(onRevoked).not.toHaveBeenCalled();
  });

  it("shows the server's reason when the revoke fails", async () => {
    const { onRevoked } = setup({
      error: { status: 400, data: { message: "Too many items" } },
    });

    await confirmRevoke();

    expect(await screen.findByText("Too many items")).toBeInTheDocument();
    expect(onRevoked).not.toHaveBeenCalled();
  });

  it.each([
    ["a response with no body", { status: 500 }],
    ["a response with an empty body", { status: 500, data: {} }],
    ["no response at all", new NetworkError("Failed to fetch")],
  ])(
    "falls back to the feature's own message for %s",
    async (_description, error) => {
      const { onRevoked } = setup({ error });

      await confirmRevoke();

      expect(
        await screen.findByText("Could not revoke items."),
      ).toBeInTheDocument();
      expect(screen.queryByText("Failed to fetch")).not.toBeInTheDocument();
      expect(screen.queryByText(/^Revoked /)).not.toBeInTheDocument();
      expect(onRevoked).not.toHaveBeenCalled();
    },
  );
});
