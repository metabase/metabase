import userEvent from "@testing-library/user-event";

import { mockSettings } from "__support__/settings";
import { screen } from "__support__/ui";
import { setup as setupMetabot } from "metabase/metabot/tests/utils";
import { createMockUser } from "metabase-types/api/mocks";

import { TroubleshootingChat } from "./TroubleshootingChat";
import type * as DoctorChatLazy from "./lazy";

let mockShouldFailChunkLoad = false;

// Stand in for the chunk fetch, so that a test can make it fail.
jest.mock("./lazy", () => ({
  loadDoctorChat: () =>
    mockShouldFailChunkLoad
      ? Promise.reject(new Error("Test chunk load failure"))
      : jest.requireActual<typeof DoctorChatLazy>("./lazy").loadDoctorChat(),
}));

const OTHER_HELP_CONTENT = "Diagnostic info";

function setup() {
  return setupMetabot({
    ui: (
      <>
        <TroubleshootingChat />
        <p>{OTHER_HELP_CONTENT}</p>
      </>
    ),
    currentUser: createMockUser({ is_superuser: true }),
    storeInitialState: {
      settings: mockSettings({
        "llm-metabot-configured?": true,
        "metabot-name": "Doc",
        "metabot-enabled?": true,
      }),
    },
  });
}

describe("TroubleshootingChat error boundary", () => {
  beforeEach(() => {
    mockShouldFailChunkLoad = false;
  });

  it("keeps the rest of the page and recovers when the chat chunk fails to load", async () => {
    // The boundary logs the expected error.
    const consoleErrorSpy = jest
      .spyOn(console, "error")
      .mockImplementation(() => {});
    mockShouldFailChunkLoad = true;

    setup();

    expect(
      await screen.findByText("The troubleshooting chat could not load."),
    ).toBeInTheDocument();
    expect(screen.getByText(OTHER_HELP_CONTENT)).toBeInTheDocument();

    // React.lazy re-throws a rejected import forever, so the retry must build
    // a new component.
    mockShouldFailChunkLoad = false;
    await userEvent.click(screen.getByRole("button", { name: "Try again" }));

    expect(
      await screen.findByRole("heading", {
        name: "Get help from an AI assistant",
      }),
    ).toBeInTheDocument();
    expect(
      screen.queryByText("The troubleshooting chat could not load."),
    ).not.toBeInTheDocument();
    expect(screen.getByText(OTHER_HELP_CONTENT)).toBeInTheDocument();

    consoleErrorSpy.mockRestore();
  });
});
