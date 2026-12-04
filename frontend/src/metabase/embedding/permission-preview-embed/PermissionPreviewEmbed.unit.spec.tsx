import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import { act, render, screen } from "__support__/ui";
import {
  createReadyMessage,
  createTokenMessage,
} from "metabase/embedding/permission-preview/messages";

import { PermissionPreviewEmbed } from "./PermissionPreviewEmbed";

const mockComponentProvider = jest.fn<void, [{ children: React.ReactNode }]>();

jest.mock("embedding-sdk-bundle/components/public/ComponentProvider", () => ({
  ComponentProvider: (props: { children: React.ReactNode }) => {
    mockComponentProvider(props);
    return props.children;
  },
}));
jest.mock("./PermissionPreviewEmbedContent", () => ({
  PermissionPreviewEmbedContent: ({
    initialItem,
    missingItem,
    onNavigate,
  }: {
    initialItem: string;
    missingItem: string | null;
    onNavigate: (item: string) => void;
  }) => (
    <>
      <button onClick={() => onNavigate("dashboard/3")}>
        Preview of {initialItem}
      </button>
      {missingItem && <p>Missing {missingItem}</p>}
    </>
  ),
}));

const PARENT_ORIGIN = window.location.origin;
const READ_ONLY_TEXT =
  "This preview is read-only, so your change wasn't saved.";

interface SetupOpts {
  path?: string;
}

interface ParentStub {
  postMessage: jest.Mock<void, [unknown, string]>;
}

function setup({
  path = "/embed/permission-preview-content/question/12",
}: SetupOpts = {}) {
  const parent: ParentStub = {
    postMessage: jest.fn<void, [unknown, string]>(),
  };
  Object.defineProperty(window, "parent", {
    value: parent,
    configurable: true,
  });
  window.history.pushState({}, "", path);
  render(<PermissionPreviewEmbed />);
  return { parent };
}

function asWindow(parent: ParentStub) {
  // The frame only compares `event.source` with `window.parent`, which setup() replaces with this stand-in.
  return parent as unknown as MessageEventSource;
}

function receive({ data, origin, source }: MessageEventInit) {
  act(() => {
    window.dispatchEvent(new MessageEvent("message", { data, origin, source }));
  });
}

function receiveToken(parent: ParentStub) {
  receive({
    data: createTokenMessage("mbpv_a", "light"),
    origin: PARENT_ORIGIN,
    source: asWindow(parent),
  });
}

describe("PermissionPreviewEmbed", () => {
  const originalRoot = window.MetabaseRoot;

  afterEach(() => {
    Reflect.deleteProperty(window, "parent");
    window.MetabaseRoot = originalRoot;
    mockComponentProvider.mockClear();
  });

  it("says where to start when it is opened on its own", () => {
    render(<PermissionPreviewEmbed />);

    expect(
      screen.getByText(
        "Open this preview from the Preview access tab in the permissions settings.",
      ),
    ).toBeInTheDocument();
  });

  it("asks its parent for the token, at its own origin only, then opens the item of its path and tells its parent what is open", async () => {
    const { parent } = setup();

    expect(parent.postMessage).toHaveBeenCalledTimes(1);
    expect(parent.postMessage).toHaveBeenCalledWith(
      createReadyMessage(),
      PARENT_ORIGIN,
    );
    expect(screen.queryByText(/Preview of/)).not.toBeInTheDocument();

    receiveToken(parent);

    await userEvent.click(await screen.findByText("Preview of question/12"));

    expect(parent.postMessage).toHaveBeenLastCalledWith(
      { type: "metabase.permission-preview.location", item: "dashboard/3" },
      PARENT_ORIGIN,
    );
  });

  it.each([
    ["another origin", "https://evil.example", true],
    ["another window", PARENT_ORIGIN, false],
  ])("ignores a token from %s", (_description, origin, isFromParent) => {
    const { parent } = setup();

    receive({
      data: createTokenMessage("mbpv_b", "light"),
      origin,
      source: isFromParent ? asWindow(parent) : window,
    });

    expect(screen.queryByText(/Preview of/)).not.toBeInTheDocument();
  });

  it("runs the SDK against the instance's subpath", async () => {
    window.MetabaseRoot = "/metabase/";
    const { parent } = setup({
      path: "/metabase/embed/permission-preview-content/question/12",
    });

    receiveToken(parent);

    expect(await screen.findByText("Preview of question/12")).toBeVisible();
    expect(mockComponentProvider).toHaveBeenCalledWith(
      expect.objectContaining({
        authConfig: { metabaseInstanceUrl: `${PARENT_ORIGIN}/metabase` },
      }),
    );
  });

  it("tells the preview's content about an item the server says doesn't exist", async () => {
    const { parent } = setup();
    receiveToken(parent);
    fetchMock.get("path:/api/card/12", 404);

    await act(async () => {
      await window.fetch("/api/card/12");
    });

    expect(await screen.findByText("Missing question/12")).toBeVisible();
  });

  it("tells the person a write was refused because the preview is read-only", async () => {
    const { parent } = setup();
    receiveToken(parent);
    fetchMock.post("path:/api/card", {
      status: 403,
      body: {
        message: "A preview is read-only.",
        "error-code": "preview-read-only",
      },
    });

    await act(async () => {
      await window.fetch("/api/card", { method: "POST" });
    });

    expect(await screen.findByText(READ_ONLY_TEXT)).toBeVisible();
    expect(screen.getByRole("status")).toHaveStyle({
      padding: "var(--mantine-spacing-lg)",
    });
  });

  it("tells the person a typed SQL run was refused because the preview is read-only", async () => {
    const { parent } = setup();
    receiveToken(parent);
    fetchMock.post("path:/api/dataset", {
      status: 403,
      body: {
        error:
          "This preview is read-only, so only saved SQL questions can run.",
        error_type: "missing-required-permissions",
        "ex-data": { "error-code": "preview-read-only" },
      },
    });

    await act(async () => {
      await window.fetch("/api/dataset", { method: "POST" });
    });

    expect(await screen.findByText(READ_ONLY_TEXT)).toBeVisible();
  });

  it("takes the read-only message away after 4 seconds", async () => {
    jest.useFakeTimers();
    const { parent } = setup();
    receiveToken(parent);
    fetchMock.post("path:/api/card", {
      status: 403,
      body: { "error-code": "preview-read-only" },
    });

    await act(async () => {
      await window.fetch("/api/card", { method: "POST" });
    });
    expect(await screen.findByText(READ_ONLY_TEXT)).toBeVisible();

    act(() => {
      jest.advanceTimersByTime(4000);
    });

    expect(screen.queryByText(READ_ONLY_TEXT)).not.toBeInTheDocument();
    jest.useRealTimers();
  });
});
