import userEvent from "@testing-library/user-event";
import fetchMock from "fetch-mock";

import {
  setupTenantEntpoints,
  setupUsersEndpoints,
} from "__support__/server-mocks";
import { mockSettings } from "__support__/settings";
import { createMockState } from "__support__/state";
import {
  act,
  fireEvent,
  renderWithProviders,
  screen,
  waitFor,
} from "__support__/ui";
import {
  createLocationMessage,
  createReadyMessage,
  createTokenMessage,
} from "metabase/embedding/permission-preview/messages";
import { setBasename } from "metabase/utils/basename";
import { type Deferred, defer } from "metabase/utils/promise";
import { createMockUser } from "metabase-types/api/mocks";

import { PreviewAccessPage } from "./PreviewAccessPage";

const SESSION_URL = "path:/api/ee/permission_debug/preview/session";
const END_URL = "express:/api/ee/permission_debug/preview/session/:id";
const TEN_MINUTES_MS = 10 * 60 * 1000;
const OWN_ORIGIN = window.location.origin;

const USERS = [
  createMockUser({
    id: 2,
    common_name: "Sandy Sales",
    email: "sandy@example.com",
  }),
  createMockUser({
    id: 3,
    common_name: "Tina Tenant",
    email: "tina@example.com",
  }),
];

interface SetupOpts {
  initialItem?: string | null;
  refusal?: { status: number; body: object };
  firstPreviewLastsMs?: number;
  holdStart?: boolean;
}

function setup({
  initialItem = "question/12",
  refusal,
  firstPreviewLastsMs = TEN_MINUTES_MS,
  holdStart = false,
}: SetupOpts = {}) {
  setupUsersEndpoints(USERS);
  setupTenantEntpoints([]);

  const startHeld: Deferred<void> = defer<void>();
  let previewCount = 0;
  fetchMock.post(SESSION_URL, async () => {
    if (holdStart) {
      await startHeld.promise;
    }
    if (refusal) {
      return refusal;
    }
    previewCount += 1;
    const lastsMs = previewCount === 1 ? firstPreviewLastsMs : TEN_MINUTES_MS;
    return {
      id: previewCount,
      token: `mbpv_token-${previewCount}`,
      expires_at: new Date(Date.now() + lastsMs).toISOString(),
    };
  });
  fetchMock.delete(END_URL, 204);

  const { unmount } = renderWithProviders(
    <PreviewAccessPage initialItem={initialItem} />,
    {
      storeInitialState: createMockState({
        settings: mockSettings({ "use-tenants": false }),
        currentUser: createMockUser({ is_superuser: true }),
      }),
    },
  );

  return { unmount, releaseStart: () => startHeld.resolve() };
}

async function getFrame(name: string) {
  const frame = await screen.findByTitle(`What ${name} sees`);

  if (!(frame instanceof HTMLIFrameElement)) {
    throw new Error("the preview is not in an iframe");
  }
  return frame;
}

// jsdom loads no document into the frame and has no `innerText`, which the page reads
// to tell a frame that has painted its item from one that is still blank
function loadFrame(frame: HTMLIFrameElement) {
  const frameBody = document.createElement("body");
  Object.defineProperty(frameBody, "innerText", {
    get: () => frameBody.textContent ?? "",
  });
  Object.defineProperty(frame, "contentDocument", {
    value: { body: frameBody },
  });
  fireEvent.load(frame);
}

function showFrameContent(frame: HTMLIFrameElement, text: string) {
  act(() => {
    frame.contentDocument?.body.append(text);
  });
}

function sendMessage(
  data: unknown,
  source: MessageEventSource | null,
  origin = OWN_ORIGIN,
) {
  act(() => {
    window.dispatchEvent(new MessageEvent("message", { data, origin, source }));
  });
}

function mockScreen({ isSmall = false }: { isSmall?: boolean } = {}) {
  let isSmallNow = isSmall;
  const listeners = new Set<() => void>();
  const query: MediaQueryList = {
    media: "",
    get matches() {
      return isSmallNow;
    },
    onchange: null,
    dispatchEvent: () => true,
    addListener: () => {},
    removeListener: () => {},
    addEventListener: (
      _type: string,
      listener: EventListenerOrEventListenerObject,
    ) => {
      if (typeof listener === "function") {
        listeners.add(() => listener(new Event("change")));
      }
    },
    removeEventListener: () => {},
  };
  window.matchMedia = () => query;

  function setSmallScreen(isSmall: boolean) {
    isSmallNow = isSmall;
    act(() => listeners.forEach((listener) => listener()));
  }

  return { setSmallScreen };
}

function startedBodies() {
  return fetchMock.callHistory
    .calls(SESSION_URL, { method: "POST" })
    .map((call) => call.options.body);
}

function endedPreviews() {
  return fetchMock.callHistory
    .calls(END_URL, { method: "DELETE" })
    .map((call) => new URL(call.url).pathname);
}

describe("PreviewAccessPage", () => {
  it("asks for a pick, then starts the picked user's preview and adds the frame only once it started", async () => {
    const { releaseStart } = setup({ holdStart: true });
    expect(
      await screen.findByText(
        "Select a user or group to see what they can open",
      ),
    ).toBeInTheDocument();
    expect(startedBodies()).toEqual([]);

    await userEvent.click(await screen.findByText("Sandy Sales"));

    await waitFor(() =>
      expect(startedBodies()).toEqual([JSON.stringify({ user_id: 2 })]),
    );
    expect(
      await screen.findByRole("status", { name: "Previewing as" }),
    ).toHaveTextContent("Starting the preview…");
    expect(screen.getByText("Loading…")).toBeVisible();
    expect(screen.queryByTitle(/^What .* sees$/)).not.toBeInTheDocument();

    releaseStart();

    expect(await getFrame("Sandy Sales")).toHaveAttribute(
      "src",
      "/embed/permission-preview-content/question/12",
    );
    expect(screen.queryByText("Loading…")).not.toBeInTheDocument();
    expect(
      screen.getByRole("status", { name: "Previewing as" }),
    ).toHaveTextContent("Previewing as Sandy Sales");
  });

  it("keeps the loading overlay, with the person's name, up until the item has text", async () => {
    setup();
    await userEvent.click(await screen.findByText("Sandy Sales"));
    const frame = await getFrame("Sandy Sales");

    loadFrame(frame);
    expect(screen.getByText("Loading Sandy Sales's view…")).toBeVisible();

    showFrameContent(frame, "Orders by state");
    await waitFor(() =>
      expect(
        screen.queryByText("Loading Sandy Sales's view…"),
      ).not.toBeInTheDocument(),
    );
  });

  it("shows an empty state, and no frame, while no question is open, then opens the question pasted in the box", async () => {
    setup({ initialItem: null });

    await userEvent.click(await screen.findByText("Sandy Sales"));

    expect(
      await screen.findByText(
        "Paste a question's link to see it as Sandy Sales",
      ),
    ).toBeInTheDocument();
    expect(screen.queryByTitle(/^What .* sees$/)).not.toBeInTheDocument();
    expect(screen.queryByText(/^Loading/)).not.toBeInTheDocument();
    expect(startedBodies()).toEqual([JSON.stringify({ user_id: 2 })]);
    expect(screen.getByLabelText("Address")).toHaveValue("");

    await userEvent.type(screen.getByLabelText("Address"), "42{Enter}");

    expect(await getFrame("Sandy Sales")).toHaveAttribute(
      "src",
      "/embed/permission-preview-content/question/42",
    );
    expect(
      screen.queryByText("Paste a question's link to see it as Sandy Sales"),
    ).not.toBeInTheDocument();
  });

  describe("the person's token", () => {
    it("goes to the frame that asks for it, at this origin, and not to another window or origin", async () => {
      setup();
      await userEvent.click(await screen.findByText("Sandy Sales"));
      const frame = await getFrame("Sandy Sales");
      const postMessage = jest.fn();
      frame.contentWindow!.postMessage = postMessage;

      sendMessage(createReadyMessage(), window);
      sendMessage(
        createReadyMessage(),
        frame.contentWindow,
        "https://evil.example",
      );
      expect(postMessage).not.toHaveBeenCalled();

      sendMessage(createReadyMessage(), frame.contentWindow);

      expect(postMessage).toHaveBeenCalledTimes(1);
      expect(postMessage).toHaveBeenCalledWith(
        createTokenMessage("mbpv_token-1"),
        OWN_ORIGIN,
      );
    });
  });

  it("removes the frame when the preview's time runs out, and previews the same person at the same question again", async () => {
    setup({ firstPreviewLastsMs: 100 });
    await userEvent.click(await screen.findByText("Sandy Sales"));
    await getFrame("Sandy Sales");

    expect(
      await screen.findByText("This preview ended after 10 minutes."),
    ).toBeInTheDocument();
    expect(screen.queryByTitle(/^What .* sees$/)).not.toBeInTheDocument();
    expect(screen.queryByText(/^Loading/)).not.toBeInTheDocument();

    await userEvent.click(
      await screen.findByRole("button", { name: "Preview again" }),
    );

    expect(await getFrame("Sandy Sales")).toHaveAttribute(
      "src",
      "/embed/permission-preview-content/question/12",
    );
    expect(startedBodies()).toEqual([
      JSON.stringify({ user_id: 2 }),
      JSON.stringify({ user_id: 2 }),
    ]);
    expect(
      screen.queryByText("This preview ended after 10 minutes."),
    ).not.toBeInTheDocument();
  });

  describe("picking someone else", () => {
    it("ends the preview it replaces and opens the question the frame moved to as the new person", async () => {
      setup();
      await userEvent.click(await screen.findByText("Sandy Sales"));
      const frame = await getFrame("Sandy Sales");

      sendMessage(createLocationMessage("question/13"), frame.contentWindow);
      await waitFor(() =>
        expect(screen.getByLabelText("Address")).toHaveValue("/question/13"),
      );
      await userEvent.click(screen.getByText("Tina Tenant"));

      expect(await getFrame("Tina Tenant")).toHaveAttribute(
        "src",
        "/embed/permission-preview-content/question/13",
      );
      expect(
        screen.queryByTitle("What Sandy Sales sees"),
      ).not.toBeInTheDocument();
      expect(startedBodies()).toEqual([
        JSON.stringify({ user_id: 2 }),
        JSON.stringify({ user_id: 3 }),
      ]);
      expect(endedPreviews()).toEqual([
        "/api/ee/permission_debug/preview/session/1",
      ]);
    });

    it("ends a preview that finishes starting after someone else was picked", async () => {
      const { releaseStart } = setup({ holdStart: true });
      await userEvent.click(await screen.findByText("Sandy Sales"));
      await waitFor(() => expect(startedBodies()).toHaveLength(1));
      await userEvent.click(screen.getByText("Tina Tenant"));
      await waitFor(() => expect(startedBodies()).toHaveLength(2));

      releaseStart();

      await waitFor(() =>
        expect(endedPreviews()).toEqual([
          "/api/ee/permission_debug/preview/session/1",
        ]),
      );
      expect(await getFrame("Tina Tenant")).toBeInTheDocument();
      expect(
        screen.queryByTitle("What Sandy Sales sees"),
      ).not.toBeInTheDocument();
    });
  });

  it("opens the question pasted in the box in a frame that loads again, under the loading overlay, in the same preview", async () => {
    setup();
    await userEvent.click(await screen.findByText("Sandy Sales"));
    const firstFrame = await getFrame("Sandy Sales");
    loadFrame(firstFrame);
    showFrameContent(firstFrame, "Orders by state");
    await waitFor(() =>
      expect(
        screen.queryByText("Loading Sandy Sales's view…"),
      ).not.toBeInTheDocument(),
    );

    await userEvent.clear(screen.getByLabelText("Address"));
    await userEvent.type(
      screen.getByLabelText("Address"),
      "http://localhost:3000/question/7-people{Enter}",
    );

    expect(await getFrame("Sandy Sales")).toHaveAttribute(
      "src",
      "/embed/permission-preview-content/question/7",
    );
    expect(screen.getByText("Loading Sandy Sales's view…")).toBeVisible();
    expect(screen.getByLabelText("Address")).toHaveValue("/question/7");
    expect(startedBodies()).toEqual([JSON.stringify({ user_id: 2 })]);
    expect(endedPreviews()).toEqual([]);
  });

  describe("on a small screen", () => {
    const bigScreenMatchMedia = window.matchMedia;

    afterEach(() => {
      window.matchMedia = bigScreenMatchMedia;
    });

    it("shows only the message, with the eye icon, between the Permissions tabs, where the list and the preview would be", async () => {
      mockScreen({ isSmall: true });
      setup();

      expect(
        await screen.findByText("Use a bigger screen to preview access"),
      ).toBeVisible();
      expect(screen.getByLabelText("eye icon")).toBeVisible();
      expect(screen.getByText("Data")).toBeVisible();
      expect(screen.getByText("Collections")).toBeVisible();
      expect(screen.queryByText("Sandy Sales")).not.toBeInTheDocument();
      expect(
        screen.queryByText("Select a user or group to see what they can open"),
      ).not.toBeInTheDocument();
      expect(screen.queryByTitle(/^What .* sees$/)).not.toBeInTheDocument();
      expect(startedBodies()).toEqual([]);
    });

    it("guard: shows the list and the preview, and no bigger-screen message, on a large screen", async () => {
      mockScreen();
      setup();

      await userEvent.click(await screen.findByText("Sandy Sales"));

      expect(await getFrame("Sandy Sales")).toBeInTheDocument();
      expect(
        screen.queryByText("Use a bigger screen to preview access"),
      ).not.toBeInTheDocument();
    });

    it("ends a running preview the way leaving the page does, and shows the message instead of the frame", async () => {
      const { setSmallScreen } = mockScreen();
      setup();
      await userEvent.click(await screen.findByText("Sandy Sales"));
      await getFrame("Sandy Sales");
      expect(endedPreviews()).toEqual([]);

      setSmallScreen(true);

      expect(
        await screen.findByText("Use a bigger screen to preview access"),
      ).toBeVisible();
      expect(screen.queryByTitle(/^What .* sees$/)).not.toBeInTheDocument();
      await waitFor(() =>
        expect(endedPreviews()).toEqual([
          "/api/ee/permission_debug/preview/session/1",
        ]),
      );

      fireEvent(window, new Event("pagehide"));
      expect(endedPreviews()).toHaveLength(1);
    });
  });

  describe("leaving, reloading and closing the tab", () => {
    it("ends the preview when the admin leaves the page", async () => {
      const { unmount } = setup();
      await userEvent.click(await screen.findByText("Sandy Sales"));
      await getFrame("Sandy Sales");
      expect(endedPreviews()).toEqual([]);

      unmount();

      await waitFor(() =>
        expect(endedPreviews()).toEqual([
          "/api/ee/permission_debug/preview/session/1",
        ]),
      );
    });

    it("ends the preview with a request that outlives the page when the tab is reloaded or closed, under the instance's subpath", async () => {
      setup();
      await userEvent.click(await screen.findByText("Sandy Sales"));
      await getFrame("Sandy Sales");
      const subpathEndUrl =
        "express:/metabase/api/ee/permission_debug/preview/session/:id";
      fetchMock.delete(subpathEndUrl, 204);
      setBasename("/metabase");

      fireEvent(window, new Event("pagehide"));
      setBasename("");

      const calls = fetchMock.callHistory.calls(subpathEndUrl, {
        method: "DELETE",
      });
      expect(calls.map((call) => new URL(call.url).pathname)).toEqual([
        "/metabase/api/ee/permission_debug/preview/session/1",
      ]);
      expect(calls[0].options.keepalive).toBe(true);
    });
  });

  describe("a refused start", () => {
    it.each([
      ["a question is open", "question/12"],
      ["no question is open", null],
    ])(
      "shows the server's message, and no band, frame, loading overlay or empty state, when %s",
      async (_description, initialItem) => {
        setup({
          initialItem,
          refusal: {
            status: 400,
            body: {
              message: "Only active users who aren't admins can be previewed.",
              "error-code": "preview-target-deactivated",
            },
          },
        });

        await userEvent.click(await screen.findByText("Sandy Sales"));

        expect(
          await screen.findByText(
            "Only active users who aren't admins can be previewed.",
          ),
        ).toBeVisible();
        expect(
          screen.queryByRole("status", { name: "Previewing as" }),
        ).not.toBeInTheDocument();
        expect(screen.queryByTitle(/^What .* sees$/)).not.toBeInTheDocument();
        expect(screen.queryByText(/^Loading/)).not.toBeInTheDocument();
        expect(
          screen.queryByText(/^Paste a question's link/),
        ).not.toBeInTheDocument();
      },
    );
  });
});
