import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";
import { lazy, useState } from "react";

import { fireEvent, screen } from "__support__/ui";

import { setup } from "../tests/utils";

import { Metabot } from "./Metabot";
import { createLazyMetabotChat } from "./MetabotChat/lazy";

jest.mock("./MetabotChat/lazy", () => ({
  createLazyMetabotChat: jest.fn(),
  prefetchMetabotChat: jest.fn(),
}));

it("preserves Retry focus on a parent update and reloads the failed chat", async () => {
  const failure = new Error("Chat chunk failed");
  jest
    .mocked(createLazyMetabotChat)
    .mockReturnValueOnce(
      lazy(async () => {
        throw failure;
      }),
    )
    .mockReturnValue(
      lazy(async () => ({ default: () => <div>Recovered chat</div> })),
    );
  fetchMock.post("path:/api/frontend-errors", 204);
  const reportError = console.error;
  const expectedError = jest
    .spyOn(console, "error")
    .mockImplementation((message: unknown, ...args: unknown[]) => {
      if (
        message !== failure &&
        typeof message === "string" &&
        !message.includes(failure.message)
      ) {
        reportError(message, ...args);
      }
    });

  function Parent() {
    const [changed, setChanged] = useState(false);
    return (
      <>
        <button onClick={() => setChanged(true)}>
          {changed ? "Updated" : "Update parent"}
        </button>
        <Metabot config={{ agentId: "omnibot", suggestionModels: [] }} />
      </>
    );
  }

  try {
    setup({ ui: <Parent /> });
    const retry = await screen.findByRole("button", { name: "Try again" });
    retry.focus();
    fireEvent.click(screen.getByRole("button", { name: "Update parent" }));
    expect(screen.getByRole("button", { name: "Updated" })).toBeVisible();
    expect(screen.getByRole("button", { name: "Try again" })).toHaveFocus();
    await userEvent.keyboard("{Enter}");
    expect(await screen.findByText("Recovered chat")).toBeVisible();
  } finally {
    expectedError.mockRestore();
  }
});
